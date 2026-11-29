import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, build_opener
import uuid

import observation
import update_application as app

ROOT = app.ROOT
REQUEST = app.QUEUE / "transfer"
PROGRESS = app.STATE / "transfer.json"
TRANSFER = ROOT / "updates/transfer-work"


def progress(stage, issue=None):
    app.save(PROGRESS, {"stage": stage, "detail": issue})


def remote(job, operation, payload=None):
    req = Request("https://growerhub.ru/api/farm-node/" + str(job["farmId"]) + "/" + operation,
                  data=None if payload is None else json.dumps(payload).encode(),
                  headers={"Content-Type":"application/json", "X-Farm-Link":job["token"], "X-Farm-Generation":job["generation"]})
    try:
        return build_opener(app.FixedOrigin()).open(req, timeout=65)
    except HTTPError as exc:
        try: detail = json.loads(exc.read(4096)).get("detail")
        except ValueError: detail = None
        raise ValueError(detail if isinstance(detail,str) and len(detail)<240 else "Проверьте связь и привязку фермы на сайте") from None


def download(job, kind, target):
    with remote(job,"snapshot/"+kind) as response:
        expected=response.headers.get("X-Snapshot-SHA256","")
        if not re.fullmatch("[a-f0-9]{64}",expected): raise ValueError("Снимок не подтверждён сайтом")
        digest=hashlib.sha256(); size=0
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as sink:
            temp=Path(sink.name)
            try:
                while chunk:=response.read(65536):
                    size+=len(chunk)
                    if size>128*1024*1024: raise ValueError("Снимок слишком большой")
                    digest.update(chunk); sink.write(chunk)
                if digest.hexdigest()!=expected: raise ValueError("Загрузите снимок ещё раз")
                sink.flush(); os.fsync(sink.fileno()); temp.replace(target)
            finally: temp.unlink(missing_ok=True)
    data=app.load(target)
    if data.get("farm")!=job["farmId"] or data.get("kind")!=kind: raise ValueError("Сайт вернул снимок другой фермы")
    return data


def docker(*args, cwd=None):
    return subprocess.check_output(["docker",*args],cwd=cwd or ROOT,stderr=subprocess.DEVNULL,timeout=100,text=True)


def predecessor(source):
    ids=docker("ps","-aq","--filter","label=com.docker.compose.service").split()
    candidates=json.loads(docker("inspect",*ids)) if ids else []
    matches=[c for c in candidates if any(m.get("Destination")=="/app/connector.json" and
             Path(m.get("Source","")).resolve()==source for m in c["Mounts"])]
    if len(matches)!=1: raise ValueError("Подключите действующий облачный коннектор этого координатора к установке")
    return matches[0]


def prepare_gate(job, coordinators):
    if not coordinators: return None
    cfg=app.config()
    if len(coordinators)!=1 or not cfg.get("LOCAL_CONNECTOR_SOURCE"):
        raise ValueError("Укажите действующий коннектор каждого координатора при установке сервера")
    source=Path(cfg["LOCAL_CONNECTOR_SOURCE"]).resolve(strict=True)
    original=app.load(source)
    if original.get("cloud",{}).get("base_topic")!=coordinators[0]["base_topic"]:
        raise ValueError("На сервере настроен другой координатор")
    current=predecessor(source); labels=current["Config"]["Labels"]
    service=labels["com.docker.compose.service"]; directory=Path(labels["com.docker.compose.project.working_dir"])
    files=[Path(x) for x in labels["com.docker.compose.project.config_files"].split(",")]
    if not re.fullmatch(r"[a-zA-Z0-9_-]+",service) or not directory.is_absolute() or files[0].parent!=directory or files[0].name not in {"compose.yaml","compose.yml","docker-compose.yml","docker-compose.yaml"}:
        raise ValueError("Проверьте способ запуска существующего коннектора")
    overrides=[p for p in directory.iterdir() if p.name in {"compose.override.yaml","compose.override.yml","docker-compose.override.yml","docker-compose.override.yaml"}]
    if len(overrides)>1: raise ValueError("Проверьте дополнительные файлы Compose коннектора")
    override=overrides[0] if overrides else directory/"compose.override.yaml"
    if any(p not in (files[0],override) for p in files): raise ValueError("У коннектора есть дополнительные настройки Compose")
    state=ROOT/"broker/authority"; state.mkdir(parents=True,exist_ok=True);state.chmod(0o755)
    boot=state/"owner.json"
    if boot.exists() and app.load(boot).get("generation")!=job["generation"] and app.load(boot).get("owner")!="cloud":
        raise ValueError("Сначала верните прежнего исполнителя в облако")
    if not boot.exists() or app.load(boot).get("generation")!=job["generation"]:
        app.atomic(boot,json.dumps(dict(owner="cloud",generation=job["generation"])).encode(),0o644)
    if "GROWERHUB_CLOUD_GATE="+job["generation"] in current["Config"]["Env"]: return source
    import yaml
    contents=yaml.safe_load(override.read_text()) or {} if override.exists() else {}
    svc=contents.setdefault("services",{}).setdefault(service,{})
    volumes=svc.setdefault("volumes",[])
    work=current["Config"]["WorkingDir"].rstrip("/")
    if not re.fullmatch(r"/[a-zA-Z0-9_./-]+",work) or ".." in Path(work).parts: raise ValueError("Неизвестный каталог коннектора")
    mounts=[str(ROOT/"connector.mjs")+":"+work+"/connector.mjs:ro",str(state)+":/run/farm-authority:ro"]
    for mount in mounts:
        if mount not in volumes: volumes.append(mount)
    env=svc.setdefault("environment",{})
    if isinstance(env,list):
        env[:]=[e for e in env if not e.startswith("GROWERHUB_CLOUD_GATE=")];env.append("GROWERHUB_CLOUD_GATE="+job["generation"])
    else: env["GROWERHUB_CLOUD_GATE"]=job["generation"]
    before=override.read_bytes() if override.exists() else None
    proposed=yaml.safe_dump(contents,sort_keys=False,allow_unicode=True).encode()
    if before is not None and not (TRANSFER/"previous-override").exists(): app.atomic(TRANSFER/"previous-override",before,0o600)
    app.atomic(override,proposed,0o644)
    args=["compose","-p",labels["com.docker.compose.project"],"-f",str(files[0]),"-f",str(override)]
    try:
        docker(*args,"config","--quiet",cwd=directory)
        docker(*args,"up","-d","--no-deps","--pull","never",service,cwd=directory)
        after=predecessor(source)
        if not after["State"]["Running"] or "GROWERHUB_CLOUD_GATE="+job["generation"] not in after["Config"]["Env"]:
            raise ValueError("Облачный коннектор не подтвердил готовность")
    except Exception:
        if before is None: override.unlink(missing_ok=True)
        else: app.atomic(override,before,0o644)
        rollback=["compose","-p",labels["com.docker.compose.project"],"-f",str(files[0])]
        if before is not None: rollback+=["-f",str(override)]
        docker(*rollback,"up","-d","--no-deps","--pull","never",service,cwd=directory)
        raise
    return source


def local_board(device, since):
    if not re.fullmatch("GROVIKA_[A-F0-9]{6}",device): raise ValueError("Некорректная плата фермы")
    return app.sql(app.db_name(), f"""SELECT EXISTS(SELECT 1 FROM device_state_last WHERE device_id='{device}'
      AND updated_at>=to_timestamp({int(since)}) AND state_json::jsonb->>'broker_route'='local'
      AND state_json::jsonb->>'broker_mode'='reliability' AND lower(state_json::jsonb->'pump'->>'status')='off');""")=="t"


def configure(source, boards):
    args=["python3",str(ROOT/"configure_mqtt.py"),"--network",app.config().get("LOCAL_ZIGBEE_NETWORK","smarthome_default")]
    if source: args+=["--connector",str(source)]
    for device in boards: args+=["--device",device]
    subprocess.run(args,check=True,timeout=110,stdout=subprocess.DEVNULL)
    app.compose("--profile","mqtt","up","-d","--no-deps","--pull","never","broker",timeout=85)
    app.compose("kill","--signal","SIGHUP","broker")


def transfer(job):
    if job.get("action")=="standalone":
        if app.sql(app.db_name(),"SELECT count(*) FROM automation_rooms;")!="0":
            raise ValueError("На сервере уже есть ферма")
        progress("activating")
        app.select_runtime({"LOCAL_OBSERVE_ONLY":"false"})
        configure(None,[])
        app.compose("up","-d","--no-deps","--force-recreate","--pull","never","backend",timeout=100)
        app.healthy()
        progress("standalone")
        return
    farm=job["farmId"]
    generation=job["generation"]
    if type(farm) is not int or farm<1 or str(uuid.UUID(generation))!=generation or not re.fullmatch("[a-zA-Z0-9_-]{43}",job["token"]):
        raise ValueError("Проверьте код подключения")
    if job["action"] not in {"observation","handover"}: raise ValueError("Неизвестное действие")
    TRANSFER.mkdir(mode=0o700,exist_ok=True)
    snapshot=TRANSFER/(generation+".json")
    if job["action"]=="observation":
        progress("importing")
        download(job,"observation",snapshot); observation.restore(snapshot,job)
        snapshot.unlink(missing_ok=True); progress("observing"); return
    source=None
    if not snapshot.exists():
        progress("preparing")
        roster=app.load(TRANSFER/(generation+"-roster.json"))
        if not roster:
            roster=download(job,"observation",TRANSFER/(generation+"-roster.json"))
        source=prepare_gate(job,roster["zigbee_coordinators"])
        with remote(job,"begin",{}) as response: response.read(4096)
        progress("transferring")
        data=download(job,"handover",snapshot)
    else: data=app.load(snapshot)
    if data["generation"]!=generation or data["farm"]!=farm: raise ValueError("Изменилась привязка фермы")
    cfg=app.config()
    if data["zigbee_coordinators"] and source is None: source=prepare_gate(job,data["zigbee_coordinators"])
    boards=[r["device_id"] for r in data["devices"]]
    checkpoint=hashlib.sha256(snapshot.read_bytes()).hexdigest()
    if app.sql(app.db_name(),f"SELECT coalesce(checkpoint,'') FROM farm_execution WHERE farm_id={farm} AND generation='{generation}';")!=checkpoint:
        observation.restore(snapshot)
    started=time.time()-90
    if cfg.get("LOCAL_OBSERVE_ONLY","true").lower()=="true":
        progress("connecting")
        configure(source,boards)
        for device in boards:
            if not local_board(device,started):
                with remote(job,"enroll",app.load(ROOT/"broker/profiles"/(device+".json"))) as response: response.read(4096)
        deadline=time.monotonic()+90
        while not all(local_board(device,started) for device in boards):
            if time.monotonic()>deadline: raise ValueError("Ждём сообщения Grovika с локального MQTT. Проверьте питание платы и повторите передачу")
            time.sleep(2)
    progress("activating")
    app.select_runtime({"LOCAL_OBSERVE_ONLY":"false","LOCAL_GATE_GENERATION":generation})
    configure(source,boards)
    if source:
        state=ROOT/"broker/authority/owner.json"
        app.atomic(state,json.dumps(dict(owner="local",generation=generation)).encode(),0o644)
    services=["backend"]+(["relay"] if source else [])
    app.compose("--profile","mqtt","--profile","zigbee","up","-d","--no-deps","--force-recreate","--pull","never",*services,timeout=100)
    deadline=time.monotonic()+95
    while app.sql(app.db_name(),f"SELECT authority FROM farm_execution WHERE farm_id={farm} AND generation='{generation}';")!="local":
        if time.monotonic()>deadline: raise ValueError("Ожидается подтверждение передачи на сайте. Проверьте связь и повторите")
        time.sleep(2)
    snapshot.unlink(missing_ok=True); (TRANSFER/(generation+"-roster.json")).unlink(missing_ok=True)
    progress("complete")


def main():
    os.umask(0o077)
    if not REQUEST.is_file(): return
    with (ROOT/"updates/worker.lock").open("a") as lock:
        fcntl.flock(lock,fcntl.LOCK_EX)
        try: transfer(app.load(REQUEST))
        except (ValueError, FileNotFoundError) as error:
            detail=str(error)
            progress("attention",detail if isinstance(error,ValueError) and any("А"<=c<="я" for c in detail) else "Проверьте параметры локальной установки и повторите")
        except Exception:
            progress("attention","Проверьте связь с сайтом и локальным брокером, затем повторите передачу")
        finally: REQUEST.unlink(missing_ok=True)


if __name__=="__main__":
    main()
