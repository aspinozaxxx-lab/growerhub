import base64
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import ssl
import subprocess
import tarfile
import tempfile
import time
from urllib.request import build_opener, HTTPRedirectHandler, Request, urlopen
from urllib.error import HTTPError


ROOT = Path("/opt/growerhub-local")
RELEASES = ROOT / "updates/releases"
STATE = ROOT / "updates/state"
QUEUE = ROOT / "updates/requests"
JOURNAL = ROOT / "updates/transaction.json"
TRUST = Path("/etc/growerhub-local/release-public.pem")
MAX_DOWNLOAD = 256 * 1024 * 1024
MAX_UNPACKED = 512 * 1024 * 1024


def atomic(path, value, mode=0o640):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
        temp = Path(stream.name)
        try:
            os.fchmod(stream.fileno(), mode)
            if path.parent == STATE: os.fchown(stream.fileno(), 0, 65534)
            stream.write(value)
            stream.flush()
            os.fsync(stream.fileno())
        except BaseException:
            temp.unlink(missing_ok=True)
            raise
    try:
        os.replace(temp, path)
        fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try: os.fsync(fd)
        finally: os.close(fd)
    finally: temp.unlink(missing_ok=True)


def load(path, default=None):
    return json.loads(path.read_bytes()) if path.is_file() else default


def save(path, obj):
    atomic(path, json.dumps(obj, ensure_ascii=False).encode())


def status(**changes):
    result = load(STATE/"status.json", {})
    result.update(changes)
    save(STATE/"status.json", result)
    return result


def config():
    return dict(l.split("=",1) for l in (ROOT/".env").read_text().splitlines() if l and not l.startswith("#"))


def select_runtime(values):
    cfg = config()
    for k, v in values.items():
        if v is None: cfg.pop(k, None)
        else: cfg[k] = v
    atomic(ROOT/".env", "".join(k+"="+v+"\n" for k,v in cfg.items()).encode(), 0o600)


def compose(*args, timeout=60, stdin=None):
    return subprocess.run(["docker","compose",*args],cwd=ROOT, text=True,input=stdin,
                          stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=timeout).stdout


def db_name():
    name = config().get("LOCAL_DATABASE_NAME","growerhub")
    if not re.fullmatch(r"growerhub(?:_u[0-9]+(?:_[a-f0-9]{8})?)?",name): raise ValueError("database")
    return name


def sql(db, query, timeout=40):
    return compose("exec","-T","db","psql","-U","growerhub","-d",db,"-XqAt","-v","ON_ERROR_STOP=1",
                   stdin=query,timeout=timeout).strip()


def online(farm, generation):
    import uuid
    farm = int(farm)
    generation = str(uuid.UUID(generation))
    return sql(db_name(),f"""SELECT EXISTS(SELECT 1 FROM farm_execution WHERE farm_id={farm}
      AND generation='{generation}' AND node_token IS NOT NULL) AND NOT EXISTS(SELECT 1 FROM farm_execution WHERE mode='autonomous')
      AND NOT EXISTS(SELECT 1 FROM farm_execution_changes WHERE mode='autonomous' AND status IN ('applying','pending') AND apply_after<=now());""") == "t"


class FixedOrigin(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl): return None


def fetch(job, name):
    if not re.fullmatch(r"(?:latest\.json|[0-9a-f]{64}\.tgz)", name): raise ValueError("file")
    req=Request("https://growerhub.ru/api/farm-node/"+str(int(job["farm"]))+"/release/"+name,
                headers={"X-Farm-Link":job["token"],"X-Farm-Generation":job["generation"]})
    return build_opener(FixedOrigin()).open(req,timeout=12)


def verify(envelope):
    raw=base64.b64decode(envelope["manifest"],validate=True)
    signature=base64.b64decode(envelope["signature"],validate=True)
    if len(raw)>8192 or len(signature)!=64: raise ValueError("signature")
    with tempfile.TemporaryDirectory(dir=RELEASES) as t:
        p=Path(t)
        (p/"manifest").write_bytes(raw); (p/"signature").write_bytes(signature)
        subprocess.run(["openssl","pkeyutl","-verify","-pubin","-inkey",str(TRUST),"-rawin","-in",str(p/"manifest"),
                        "-sigfile",str(p/"signature")],check=True,timeout=6,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    m=json.loads(raw)
    if (m.get("format")!=1 or not re.fullmatch("[0-9a-f]{64}",m["id"]) or not re.fullmatch("[0-9a-f]{64}",m["sha256"])
            or not 0<m["size"]<=MAX_DOWNLOAD or not isinstance(m["sequence"],int) or m["sequence"]<1
            or not re.fullmatch(r"[0-9]{4}\.[0-9]{2}\.[0-9]{2}\.[0-9]+",m["version"])): raise ValueError("manifest")
    if m["sequence"]<load(STATE/"status.json",{}).get("installedSequence",0): raise ValueError("old_release")
    return m


def cancelled():
    if (QUEUE/"cancel").exists(): raise InterruptedError("cancelled")


def download(job, m):
    target=RELEASES/(m["id"]+".tgz")
    status(stage="downloading",downloaded=False)
    with tempfile.NamedTemporaryFile(dir=RELEASES,delete=False) as dst:
        temp=Path(dst.name)
        try:
            digest=hashlib.sha256(); count=0; last,policy=0,0
            with fetch(job,m["id"]+".tgz") as r:
                while chunk:=r.read(256*1024):
                    cancelled()
                    if time.monotonic()-policy>1:
                        if not online(job["farm"],job["generation"]): raise InterruptedError("offline")
                        policy=time.monotonic()
                    count+=len(chunk)
                    if count>m["size"]: raise ValueError("size")
                    dst.write(chunk); digest.update(chunk)
                    if time.monotonic()-last>1: status(received=count); last=time.monotonic()
            if count!=m["size"] or digest.hexdigest()!=m["sha256"]: raise ValueError("checksum")
            dst.flush(); os.fsync(dst.fileno()); temp.replace(target)
        finally: temp.unlink(missing_ok=True)
    status(stage="ready",downloaded=True,received=count,error=None)


def unpack(m):
    target=RELEASES/m["id"]
    archive=RELEASES/(m["id"]+".tgz")
    with archive.open("rb") as src:
        if hashlib.file_digest(src,"sha256").hexdigest()!=m["sha256"]: raise ValueError("checksum")
    if target.exists():
        if (target/"verified").read_text()==m["sha256"]: return target
        raise ValueError("candidate")
    with tempfile.TemporaryDirectory(dir=RELEASES) as work:
        dest=Path(work)/"content"; dest.mkdir()
        total=0; members=0
        with tarfile.open(archive, "r|gz") as source:
            for item in source:
                members+=1; total+=item.size
                path=Path(item.name)
                if (members>30000 or total>MAX_UNPACKED or not item.isfile() or path.is_absolute() or ".." in path.parts
                        or not (item.name=="app.jar" or item.name.startswith("web/"))):
                    raise ValueError("archive")
                output=dest/path
                output.parent.mkdir(parents=True,exist_ok=True)
                with output.open("xb") as w, source.extractfile(item) as src: shutil.copyfileobj(src,w)
                output.chmod(0o644)
        if not (dest/"web/app/index.html").is_file() or not (dest/"app.jar").is_file(): raise ValueError("incomplete")
        for path in dest.rglob("*"):
            if path.is_dir(): path.chmod(0o755)
        (dest/"verified").write_text(m["sha256"]); dest.chmod(0o755); dest.replace(target)
    return target


def healthy():
    cfg=config(); tls=ssl.create_default_context(cafile=cfg["LOCAL_TLS_CERT"])
    base=cfg["LOCAL_PUBLIC_URL"]
    for attempt in range(35):
        try:
            with urlopen(base+"/health",context=tls,timeout=3) as r:
                if json.load(r).get("status")!="ok": raise ValueError()
            try:
                with urlopen(base+"/api/automation/farms",context=tls,timeout=5): raise ValueError()
            except HTTPError as e:
                if e.code not in (401,403): raise
            if sql(db_name(),"SELECT count(*) FROM users;")=="0": raise ValueError()
            with urlopen(base+"/app/",context=tls,timeout=3) as r:
                if b"</html>" not in r.read(262144).lower(): raise ValueError()
            return
        except Exception:
            if attempt==34: raise RuntimeError("health")
            time.sleep(2)


def restart():
    compose("up","-d","--no-deps","--force-recreate","--pull","never","backend","web",timeout=90)
    healthy()


def restore(journal):
    status(stage="restoring")
    select_runtime(journal["previous"])
    restart()
    (STATE/"paused").unlink(missing_ok=True); JOURNAL.unlink()
    status(stage="restored",error="health")


def unfinished_watering(database):
    has_reports=sql(database,"SELECT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_name='device_state_last' AND column_name='direct_pump_at');")=="t"
    if not has_reports:
        return sql(database,"SELECT EXISTS(SELECT 1 FROM pump_watering_sessions WHERE finished_at IS NULL);")=="t"
    # Proverka fizicheskogo OFF dlya prosrochennogo odnogo intervala, zapis zakroyet worker.
    return sql(database,"""SELECT EXISTS(SELECT 1 FROM pump_watering_sessions w WHERE w.finished_at IS NULL AND NOT EXISTS (
      SELECT 1 FROM device_state_last s WHERE s.device_id=w.device_key AND s.direct_broker_route='local'
        AND s.direct_pump_status='off' AND s.direct_pump_at>timezone('UTC',now())-interval '2 minutes'
        AND w.phase='running' AND w.mode='timed' AND NOT w.pulse_enabled AND w.planned_duration_s>0
        AND s.direct_pump_at>greatest(w.phase_started_at,w.last_command_at)+make_interval(secs=>w.planned_duration_s)
    ));""")=="t"


def require_idle_transfer(database):
    managed=sql(database,"SELECT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_name='farm_execution' AND column_name='handoff_id');")=="t"
    if managed and sql(database,"SELECT EXISTS (SELECT 1 FROM farm_execution WHERE handoff_id IS NOT NULL OR (standby_phase IS NOT NULL AND standby_phase NOT IN ('local','parked')));")=="t":
        raise ValueError("standby")
    for path in STATE.glob("standby-*.json"):
        owner=load(path,{}).get("owner")
        if owner=="local": continue
        match=re.fullmatch(r"standby-([1-9][0-9]*)\.json",path.name)
        if not (managed and owner=="cloud" and match and sql(database,f"""SELECT EXISTS (SELECT 1 FROM farm_execution
            WHERE farm_id={int(match[1])} AND mode='cloud' AND authority='cloud' AND standby_phase='parked');""")=="t"):
            raise ValueError("standby")


def install(m):
    current=load(STATE/"status.json",{})
    if current.get("installedId")==m["id"]: return
    before=db_name()
    require_idle_transfer(before)
    if not current.get("downloaded"): raise ValueError("download_first")
    candidate=unpack(m)
    cfg=config()
    size=int(sql(before,"SELECT pg_database_size(current_database());"))
    free=int(compose("exec","-T","db","df","-Pk","/var/lib/postgresql/data").splitlines()[-1].split()[3])*1024
    if free<size+256*1024*1024: raise RuntimeError("space")
    if unfinished_watering(before): raise RuntimeError("watering")
    cancelled()
    previous={key:cfg.get(key) for key in ("LOCAL_APP_JAR","LOCAL_WEB_DIR","LOCAL_DATABASE_NAME")}
    database="growerhub_u"+str(m["sequence"])+"_"+os.urandom(4).hex()
    journal={"previous":previous,"database":database,"id":m["id"],"version":m["version"],"sequence":m["sequence"],"committed":False}
    save(JOURNAL,journal)
    atomic(STATE/"paused",b"1")
    status(stage="installing",error=None)
    try:
        compose("stop","-t","25","backend")
        require_idle_transfer(before)
        if unfinished_watering(before): raise RuntimeError("watering")
        sql("postgres",f'CREATE DATABASE "{database}" TEMPLATE "{before}";',timeout=180)
        select_runtime({"LOCAL_APP_JAR":str(candidate/"app.jar"),"LOCAL_WEB_DIR":str(candidate/"web"),"LOCAL_DATABASE_NAME":database})
        status(stage="verifying")
        restart()
        journal["committed"]=True; save(JOURNAL,journal)
    except BaseException:
        restore(journal)
        return
    finish(journal)


def update_standby_program():
    import zipfile
    candidate=config().get("LOCAL_APP_JAR")
    if not candidate or not Path(candidate).is_relative_to(RELEASES) or not Path(candidate).parent.joinpath("verified").is_file(): return
    with zipfile.ZipFile(candidate) as jar:
        name="BOOT-INF/classes/local-farm/standby.py"
        if name not in jar.namelist(): return
        if jar.getinfo(name).file_size>131072: raise ValueError("archive")
        program=jar.read(name)
    target=ROOT/"standby.py"
    if not target.is_file() or target.read_bytes()!=program:
        atomic(target,program,0o644)
        subprocess.run(["systemctl","try-restart","growerhub-local-standby.service"],check=True,timeout=25)

def finish(journal):
    update_standby_program()
    status(installedId=journal["id"],installedVersion=journal["version"],installedSequence=journal["sequence"],stage="installed",error=None)
    (STATE/"paused").unlink(missing_ok=True)
    JOURNAL.unlink(missing_ok=True)


def main():
    os.umask(0o077)
    for p in (STATE, QUEUE, RELEASES): p.mkdir(parents=True,exist_ok=True)
    with (ROOT/"updates/worker.lock").open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        request=QUEUE/"job"
        if JOURNAL.exists():
            j=load(JOURNAL)
            with (ROOT/".configure-mqtt.lock").open("a") as shared:
                fcntl.flock(shared,fcntl.LOCK_EX)
                if j["committed"]: finish(j)
                else: restore(j)
            request.unlink(missing_ok=True)
            (QUEUE/"cancel").unlink(missing_ok=True)
            return
        if not request.exists():
            (QUEUE/"cancel").unlink(missing_ok=True)
            return
        try:
            cancelled()
            job=load(request); action=job["action"]
            marker=ROOT/"updates/manifest.json"
            if action in ("check","download","update"):
                if not online(job["farm"],job["generation"]): raise InterruptedError("offline")
                if action=="check":
                    status(stage="checking",error=None)
                    with fetch(job,"latest.json") as r: raw=r.read(16385)
                    if len(raw)>16384: raise ValueError("manifest")
                    envelope=json.loads(raw); m=verify(envelope)
                    cancelled(); save(marker,envelope)
                    status(stage="available",availableId=m["id"],availableVersion=m["version"],publishedAt=m["publishedAt"],
                           bytes=m["size"],downloaded=(RELEASES/(m["id"]+".tgz")).is_file(),error=None)
                    return
            m=verify(load(marker))
            if job["release"]!=m["id"]: raise ValueError("changed")
            if action in ("download","update"): download(job,m)
            if action in ("install","update"):
                with (ROOT/".configure-mqtt.lock").open("a") as shared:
                    fcntl.flock(shared,fcntl.LOCK_EX); install(m)
            elif action!="download": raise ValueError("action")
        except InterruptedError as e: status(stage="cancelled",error=str(e))
        except Exception as e:
            code=str(e) if str(e) in {"watering","standby","old_release","checksum","changed","size","health","space","download_first"} else "update_failed"
            status(stage="failed",error=code)
        finally:
            request.unlink(missing_ok=True); (QUEUE/"cancel").unlink(missing_ok=True)


if __name__=="__main__":
    main()
