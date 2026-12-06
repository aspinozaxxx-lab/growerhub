"""Peredacha upravleniya pri otkaze domashnego prilozheniya GrowerHub."""
import base64
import fcntl
import ipaddress
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, build_opener
import uuid

import update_application as app

ROOT = app.ROOT
LEDGER = ROOT / "updates/standby.json"
GATE = ROOT / "broker/authority/owner.json"
NATIVE_CLOSED = ROOT / "updates/native-standby-closed"
PROVISION = ROOT / "updates/native-ingress-install.json"
UNITS = Path("/etc/systemd/system")
SOCKET = "growerhub-native.socket"
PROXY = "growerhub-native.service"
PERIOD = 6
FAIL_AFTER = 18
stop = threading.Event()


def unit(*args):
    subprocess.run(["systemctl", *args], check=True, stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL, timeout=16)


def ready_proxy(address):
    cfg=app.config()
    return (not PROVISION.exists() and cfg.get("LOCAL_MQTT_BIND_IP")=="127.0.0.1"
            and cfg.get("LOCAL_MQTT_BIND_PORT")=="18883" and cfg.get("LOCAL_LAN_IP")==address
            and (UNITS / SOCKET).is_file())


def install_proxy(address):
    address = str(ipaddress.IPv4Address(address))
    if ready_proxy(address):
        path=UNITS / SOCKET
        current=path.read_text()
        if ("ListenStream="+address+":8883") not in current: raise ValueError("Unexpected native socket address")
        if "FreeBind=yes" not in current:
            app.atomic(path,current.replace("[Socket]","[Socket]\nFreeBind=yes",1).encode(),0o644)
            unit("daemon-reload")
        if not NATIVE_CLOSED.exists():
            unit("start",SOCKET)
        return
    if not (ROOT / "broker/clients.json").is_file():
        return
    config_path = ROOT / "compose.yaml"
    if "LOCAL_MQTT_BIND_IP" not in config_path.read_text():
        raise ValueError("Install updated Compose file")
    proxyd = next((p for p in ("/usr/lib/systemd/systemd-socket-proxyd","/lib/systemd/systemd-socket-proxyd") if Path(p).is_file()),None)
    if not proxyd:
        raise ValueError("systemd-socket-proxyd unavailable")
    old=app.load(PROVISION)
    if old is None:
        import socket
        with socket.socket() as test:
            test.bind(("127.0.0.1",18883))
        cfg=app.config()
        old={key:cfg.get(key) for key in ("LOCAL_MQTT_BIND_IP","LOCAL_MQTT_BIND_PORT")}
        app.atomic(PROVISION,json.dumps(old).encode(),0o600)
    base = UNITS
    app.atomic(base / SOCKET, ("[Unit]\nDescription=Grovika LAN MQTTS\nConditionPathExists=!"+str(NATIVE_CLOSED)+
            "\n[Socket]\nFreeBind=yes\nListenStream="+address+":8883\n[Install]\nWantedBy=sockets.target\n").encode(),0o644)
    app.atomic(base / PROXY, ("[Unit]\nDescription=Grovika MQTT ingress\nRequires="+SOCKET+
            "\nAfter="+SOCKET+"\n[Service]\nDynamicUser=yes\nNoNewPrivileges=yes\nExecStart="+proxyd+
            " 127.0.0.1:18883\n").encode(),0o644)
    unit("daemon-reload")
    try:
        app.select_runtime(dict(LOCAL_MQTT_BIND_IP="127.0.0.1",LOCAL_MQTT_BIND_PORT="18883"))
        app.compose("--profile","mqtt","up","-d","--no-deps","--pull","never","broker",timeout=75)
        if app.compose("port","broker","8883",timeout=8).strip()!="127.0.0.1:18883":
            raise ValueError("Dedicated broker mapping did not change")
        unit("enable","--now",SOCKET)
        PROVISION.unlink()
    except Exception:
        unit("disable","--now",SOCKET)
        app.select_runtime(old)
        app.compose("--profile","mqtt","up","-d","--no-deps","--pull","never","broker",timeout=75)
        PROVISION.unlink(missing_ok=True)
        raise


def native(close):
    if close:
        if not NATIVE_CLOSED.exists():
            app.atomic(NATIVE_CLOSED,b"closed",0o600)
        unit("stop",SOCKET,PROXY)
    elif NATIVE_CLOSED.exists() or ready_proxy(app.config()["LOCAL_LAN_IP"]):
        NATIVE_CLOSED.unlink(missing_ok=True)
        try: unit("start",SOCKET)
        except Exception:
            app.atomic(NATIVE_CLOSED,b"closed",0o600)
            raise


def local_marker(job):
    return app.STATE / ("standby-"+str(job["farm"])+".json")


def fence(job, owner):
    physical=app.load(GATE)
    if not physical or physical.get("generation")!=job["generation"]:
        raise ValueError("Coordinator generation mismatch")
    data={"generation":job["generation"],"owner":owner}
    markers=(GATE, local_marker(job)) if owner=="local" else (local_marker(job),GATE)
    for path in markers:
        if app.load(path)!=data:
            app.atomic(path,json.dumps(data).encode(),0o644)


def blocked(job):
    mark=app.QUEUE / ("standby-disabled-"+str(job["farm"]))
    return mark.exists() and mark.read_text().strip()==job["generation"]


def remote(job,action,book=None):
    if blocked(job):
        raise ValueError("Autonomous policy is active")
    payload={"generation":job["generation"],"revision":job["revision"],"epoch":job["epoch"],"action":action,"runtime":book}
    data=json.dumps(payload,separators=(",",":")).encode()
    if len(data)>2000000:
        raise ValueError("Farm checkpoint too large")
    req=Request("https://growerhub.ru/api/farm-node/"+str(job["farm"])+"/standby", data=data,
                headers={"Content-Type":"application/json","X-Farm-Link":job["token"]})
    try: opened=build_opener(app.FixedOrigin()).open(req,timeout=5)
    except HTTPError as exc:
        if exc.code in (502,503,504):
            exc.close()
            raise URLError("Cloud unavailable") from None
        raise
    with opened as response:
        raw=response.read(2097153)
        if len(raw)>2097152: raise ValueError("Farm checkpoint too large")
        result=json.loads(raw)
    if not isinstance(result,dict) or not isinstance(result.get("epoch"),int):
        raise ValueError("Invalid cloud response")
    if action!="probe" and result["epoch"]!=job["epoch"]:
        raise ValueError("Unexpected cloud epoch")
    return result


def local_state(generation):
    generation=str(uuid.UUID(generation))
    result=app.sql(app.db_name(),f"""SELECT json_build_object('farm',f.farm_id,'generation',f.generation,'revision',f.revision,
      'mode',f.mode,'authority',f.authority,'token',f.node_token,'epoch',f.standby_epoch,'phase',f.standby_phase,
      'handoff',to_jsonb(f)->>'handoff_id','handoffRoute',to_jsonb(f)->>'handoff_route',
      'good',f.standby_heartbeat BETWEEN now()-interval '75 seconds' AND now()+interval '2 seconds',
      'dbTime',extract(epoch from now()),'sync',extract(epoch from f.standby_sync),'autonomy',EXISTS(SELECT 1 FROM farm_execution_changes c WHERE c.farm_id=f.farm_id
        AND c.generation=f.generation AND c.mode='autonomous' AND c.status='applying'),
      'boards',array(SELECT substr(topic_base,8) FROM farm_execution_targets WHERE farm_id=f.farm_id AND NOT local_only AND topic_base LIKE 'gh/dev/%'),
      'safe_install',NOT EXISTS(SELECT 1 FROM pump_watering_sessions WHERE active_device_key IS NOT NULL))
      FROM farm_execution f WHERE f.generation='{generation}' AND node_token IS NOT NULL;""",timeout=5)
    return json.loads(result) if result else {}


def exclusive(state):
    clients=app.load(ROOT/"broker/clients.json",{})
    boards=set(clients.get("devices",{}))
    return bool(boards) and boards<=set(state.get("boards",[]))


def persist(job,stage,**changes):
    job.update(changes,stage=stage)
    app.atomic(LEDGER,json.dumps(job).encode(),0o600)


def local_sql(job,statement,timeout=12):
    return app.sql(app.db_name(),statement,timeout=timeout)


def prepare_book(job):
    farm=int(job["farm"])
    generation=str(uuid.UUID(job["generation"]))
    rev=int(job["revision"])
    raw=local_sql(job,f"""BEGIN; SET LOCAL lock_timeout='4s';
      SELECT farm_id FROM farm_execution WHERE farm_id={farm} AND generation='{generation}' AND mode='reliability'
      AND authority='local' AND revision={rev} FOR UPDATE;
      SELECT gh_standby_runtime({farm}); COMMIT;""")
    lines=raw.splitlines()
    if len(lines)!=2 or lines[0]!=str(farm):
        raise ValueError("Farm changed during handover")
    return json.loads(lines[1])


def restore_book(job,book):
    farm=int(job["farm"])
    generation=str(uuid.UUID(job["generation"]))
    if not isinstance(book,dict) or book.get("v")!=1:
        raise ValueError("Missing recovery checkpoint")
    if job.get("islandAt") is not None:
        book={**book,"localMergeSince":job["islandAt"]}
    encoded=base64.b64encode(json.dumps(book).encode()).decode("ascii")
    result=local_sql(job,f"""BEGIN;
      WITH locked AS (SELECT farm_id FROM farm_execution WHERE farm_id={farm} AND generation='{generation}' AND authority='local'
       AND mode='reliability' AND revision={int(job['revision'])} FOR UPDATE)
       SELECT gh_apply_standby(farm_id,convert_from(decode('{encoded}','base64'),'UTF8')::jsonb) FROM locked;
      UPDATE farm_execution SET standby_since=clock_timestamp(),standby_phase='closed',standby_water_ready=true,
        standby_epoch={int(job['epoch'])} WHERE farm_id={farm} AND generation='{generation}' AND mode='reliability'
        AND revision={int(job['revision'])} RETURNING extract(epoch FROM standby_since);
      COMMIT;""")
    rows=result.splitlines()
    if len(rows)!=2 or rows[0]!="t":
        raise ValueError("Farm changed during recovery")
    return float(rows[1])


def disconnected(job,state,now):
    if not state or not state.get("good") or now-job.get("cloudSeen",now)<65:
        return False
    persist(job,"island-start",islandAt=job.get("islandAt") or state["dbTime"])
    return True


def planned_handoff(job,state,now):
    if not state:
        return job["stage"]=="parked"
    if state.get("handoff"):
        if job["stage"] not in ("local","parked"):
            return False
        direction=state.get("handoffRoute")
        if direction=="local":
            native(False)
            fence(job,"local")
        elif direction=="cloud":
            fence(job,"cloud")
            if job["stage"]!="parked":
                persist(job,"parked")
        return True
    if state["authority"]=="cloud" and state["mode"]=="cloud":
        if job["stage"]!="parked":
            persist(job,"parked",revision=state["revision"])
        return True
    if job["stage"]=="parked":
        if state["authority"]=="local" and state["mode"]=="reliability" and app.load(GATE,{}).get("owner")=="local":
            persist(job,"local",revision=state["revision"],lastGood=now)
        return True
    return False


def watch(job,state,now):
    if planned_handoff(job,state,now):
        return
    stage=job["stage"]
    if stage=="local":
        if state is not None and (not state or state["mode"]!="reliability" or state["authority"]!="local" or state["autonomy"]):
            return
        if state and state["good"]:
            if blocked(job):
                # Novaya podtverzhdennaia reviziia snimaet zapret tolko posle vozvrata iz avtonomii.
                if state["revision"]>job["revision"]:
                    (app.QUEUE/("standby-disabled-"+str(job["farm"]))).unlink(missing_ok=True)
                else: return
            if (job["revision"],job.get("native"))!=(state["revision"],exclusive(state)):
                persist(job,"local",revision=state["revision"],native=exclusive(state))
            if job.get("native") and now>=job.get("nextIngressCheck",0):
                address=app.config()["LOCAL_LAN_IP"]
                if ready_proxy(address) or state["safe_install"]:
                    install_proxy(address)
                    job["nextIngressCheck"]=now+60
            job["lastGood"]=now
            if not job.get("announced") and now>=job.get("nextRegistration",0):
                job["nextRegistration"]=now+60
                result=remote(job,"probe")
                if result.get("phase") in ("cloud","closed"):
                    fence(job,"fenced")
                    persist(job,"returning",epoch=result["epoch"])
                    return
                job["epoch"]=max(job["epoch"],result["epoch"])
                remote(job,"home")
                persist(job,"local",announced=True)
            return
        if blocked(job) or now-job.get("lastGood",now)<FAIL_AFTER:
            return
        reply=remote(job,"probe")
        epoch=max(job["epoch"],reply["epoch"])+1
        persist(job,"asking",epoch=epoch,cloudSeen=now)
        stage="asking"
    if stage=="asking":
        fence(job,"fenced")
        book=None
        if state is not None:
            if not state or state["mode"]!="reliability" or state["revision"]!=job["revision"] or state["autonomy"] or blocked(job):
                if job.get("native"): native(False)
                fence(job,"local"); persist(job,"local"); return
            try: book=prepare_book(job)
            except (subprocess.SubprocessError,OSError): book=None
            if len(json.dumps(book,separators=(",",":")).encode())>1900000: book=None
        if job.get("native") and ready_proxy(app.config()["LOCAL_LAN_IP"]):
            native(True)
        try: reply=remote(job,"assume",book)
        except HTTPError as exc:
            if exc.code!=409: raise
            current=remote(job,"probe")
            if current.get("phase")=="cloud" and current["epoch"]==job["epoch"]:
                persist(job,"cloud",cloudSeen=now)
                return
            raise
        except (URLError,TimeoutError,ConnectionError):
            if disconnected(job,state,now): return
            raise
        if reply.get("phase")!="cloud" or not 0<reply.get("leaseSeconds",0)<=60:
            raise ValueError("Cloud did not accept the lease")
        persist(job,"cloud",cloudSeen=now)
        fence(job,"cloud")
        return
    if stage=="cloud":
        ready=bool(state and state.get("good"))
        if ready and not job.get("recoveryContact"):
            persist(job,"cloud",recoveryContact=state["dbTime"])
        if not ready and job.get("recoveryContact"):
            persist(job,"cloud",recoveryContact=None)
        if not ready or not state.get("sync") or state["sync"]<job["recoveryContact"]:
            try:
                reply=remote(job,"renew")
            except HTTPError as exc:
                if exc.code!=409: raise
                current=remote(job,"probe")
                if current.get("phase")!="cloud": raise ValueError("Unexpected cloud owner")
                persist(job,"resuming",epoch=current["epoch"]+1)
                return
            except (URLError,TimeoutError,ConnectionError):
                if disconnected(job,state,now): return
                raise
            if reply.get("phase")=="cloud":
                job["cloudSeen"]=now
                fence(job,"cloud")
            return
        persist(job,"returning")
        stage="returning"
    if stage=="resuming":
        try:
            current=remote(job,"probe")
            if current["epoch"]!=job["epoch"] or current.get("phase")!="cloud":
                remote(job,"resume")
        except HTTPError: raise
        except (URLError,TimeoutError,ConnectionError):
            if disconnected(job,state,now): return
            raise
        persist(job,"cloud",cloudSeen=now)
        return
    if stage=="island-start":
        if not state or not state.get("good"): return
        fence(job,"fenced")
        native(False)
        farm=int(job["farm"])
        changed=local_sql(job,f"""UPDATE farm_execution SET standby_phase='island',standby_water_ready=false,
              standby_since=clock_timestamp() WHERE farm_id={farm} AND generation='{uuid.UUID(job["generation"])}'
              AND authority='local' AND mode='reliability' AND revision={int(job['revision'])} RETURNING farm_id;""")
        if changed!=str(farm): return
        fence(job,"local")
        persist(job,"island")
        return
    if stage=="island":
        if not state or not state.get("good") or not state.get("sync") or state["sync"]<job["islandAt"]: return
        # Oblachnye komandy uzhe zakryty na koordinatore. Dlya poliva nuzhen zhurnal.
        current=remote(job,"probe")
        if current.get("phase")=="local":
            if current["epoch"]>job["epoch"]: raise ValueError("Unexpected cloud epoch")
            farm=int(job["farm"])
            changed=local_sql(job,f"""UPDATE farm_execution SET standby_phase='local',standby_water_ready=true
                WHERE farm_id={farm} AND generation='{uuid.UUID(job["generation"])}' AND mode='reliability'
                AND authority='local' AND revision={int(job['revision'])} RETURNING farm_id;""")
            if changed==str(farm):
                persist(job,"local",lastGood=now,recoveryContact=None,islandAt=None)
            return
        if remote(job,"close").get("phase")!="closed": return
        persist(job,"returning",cloudSeen=now)
        stage="returning"
    if stage=="returning":
        fence(job,"fenced")
        try: reply=remote(job,"close")
        except HTTPError: raise
        except (URLError,TimeoutError,ConnectionError):
            if disconnected(job,state,now): return
            raise
        if reply.get("phase")!="closed": raise ValueError("Cloud still executing")
        native(False)
        if not state: return
        since=restore_book(job,reply.get("runtime"))
        persist(job,"reconcile",since=since,cloudSeen=now)
        return
    if stage=="reconcile":
        if not state or not state["good"]: return
        if not state["sync"] or state["sync"]<job["since"]:
            if now-job.get("cloudSeen",now)>=65:
                try: remote(job,"probe"); job["cloudSeen"]=now
                except HTTPError: raise
                except (URLError,TimeoutError,ConnectionError):
                    if disconnected(job,state,now): return
                    raise
            return
        try: reply=remote(job,"home")
        except HTTPError: raise
        except (URLError,TimeoutError,ConnectionError):
            if disconnected(job,state,now): return
            raise
        if reply.get("phase")!="local": raise ValueError("Cloud did not release control")
        farm=int(job["farm"])
        local_sql(job,f"UPDATE farm_execution SET standby_phase='local' WHERE farm_id={farm} AND generation='{uuid.UUID(job['generation'])}';")
        fence(job,"local")
        persist(job,"local",lastGood=now,recoveryContact=None,islandAt=None)


def refresh_updater():
    import zipfile
    candidate=app.config().get("LOCAL_APP_JAR")
    if not candidate or not Path(candidate).is_relative_to(app.RELEASES) or not Path(candidate).parent.joinpath("verified").is_file(): return
    with zipfile.ZipFile(candidate) as jar:
        name="BOOT-INF/classes/local-farm/update_application.py"
        if name not in jar.namelist(): return
        if jar.getinfo(name).file_size>131072: raise ValueError("archive")
        program=jar.read(name)
    target=ROOT/"update_application.py"
    if not target.is_file() or target.read_bytes()!=program:
        app.atomic(target,program,0o644)


def main():
    app.atomic(app.STATE/"managed-switch",b"1",0o644)
    updater_ready=False
    job=app.load(LEDGER)
    if job: job["lastGood"]=job["cloudSeen"]=time.monotonic()
    while not stop.is_set():
        try:
            cfg=app.config()
            gen=cfg.get("LOCAL_GATE_GENERATION")
            if gen and cfg.get("LOCAL_OBSERVE_ONLY","true")=="false" and not (app.STATE/"paused").exists():
                with (ROOT/"updates/worker.lock").open("a") as lock:
                    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
                    if not updater_ready and not app.JOURNAL.exists():
                        refresh_updater()
                        updater_ready=True
                    try: state=local_state(gen)
                    except (subprocess.SubprocessError, OSError): state=None
                    if job is None or job["generation"]!=gen:
                        if state and state.get("good") and state["mode"]=="reliability" and state["authority"]=="local" and not state["autonomy"]:
                            if not re.fullmatch(r"[a-zA-Z0-9_-]{43}",state["token"]): raise ValueError("Invalid link")
                            job={k:state[k] for k in ("farm","generation","revision","token")}
                            armed=app.load(local_marker(job))
                            route=app.load(GATE)
                            if not route or route.get("generation")!=gen: raise ValueError("Coordinator generation mismatch")
                            resume=route.get("owner")!="local" or state["phase"] not in (None,"local") or (armed or {}).get("owner","local")!="local"
                            persist(job,"returning" if resume else "local",epoch=max(1,state["epoch"]),native=exclusive(state),lastGood=time.monotonic(),cloudSeen=time.monotonic())
                            fence(job,"fenced" if resume else "local")
                            if not resume: local_sql(job,f"UPDATE farm_execution SET standby_phase='local' WHERE farm_id={int(job['farm'])} AND generation='{uuid.UUID(gen)}';")
                    if job and job["generation"]==gen:
                        if job["stage"]=="returning" and not job.get("announced") and state and state.get("phase")!="local":
                            current=remote(job,"probe")
                            job["epoch"]=max(job["epoch"],current["epoch"])
                        watch(job,state,time.monotonic())
        except BlockingIOError: pass
        except (ValueError,TypeError,OSError,subprocess.SubprocessError,URLError) as exc:
            # Soderzhimoe zaprosov i sekret privyazki v zhurnal ne popadayut.
            detail=exc.code if isinstance(exc,HTTPError) else (
                str(exc) if isinstance(exc,ValueError) and str(exc) in {"Missing recovery checkpoint","Farm changed during recovery",
                "Dedicated broker mapping did not change","Cloud did not accept the lease","Coordinator generation mismatch",
                "Unexpected cloud epoch","Farm changed during handover","Unexpected cloud owner","Install updated Compose file"} else "")
            failure=(job or {}).get("stage","startup"),type(exc).__name__,detail
            if failure!=getattr(main,"last_issue",None):
                print("Ozhidanie rezervnogo marshruta:",*failure,flush=True)
                main.last_issue=failure
        stop.wait(PERIOD)


if __name__=="__main__":
    os.umask(0o077)
    for sig in (signal.SIGTERM,signal.SIGINT):
        signal.signal(sig,lambda *_:stop.set())
    main()
