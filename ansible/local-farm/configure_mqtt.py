import argparse
import fcntl
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent


def write(path, value, mode=0o600, group=0):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as f:
        temporary = Path(f.name)
        try:
            os.fchmod(f.fileno(), mode)
            os.fchown(f.fileno(), 0, group)
            f.write(value)
            f.flush()
            os.fsync(f.fileno())
        except BaseException:
            temporary.unlink(missing_ok=True)
            raise
    try:
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def run(*args):
    subprocess.run(args, cwd=ROOT, check=True, stdout=subprocess.DEVNULL, timeout=50)


def certificates(directory, address):
    tls = directory / "tls"
    tls.mkdir(exist_ok=True)
    root_key = directory / "issuer.key"
    ca = tls / "ca.crt"
    if not root_key.exists() and not ca.exists():
        run("openssl","req","-x509","-newkey","rsa:2048","-nodes","-sha256","-days","3650",
            "-subj","/CN=GrowerHub Local Farm CA","-addext","basicConstraints=critical,CA:TRUE",
            "-addext","keyUsage=critical,keyCertSign,cRLSign","-keyout",str(root_key),"-out",str(ca))
    if not root_key.is_file() or not ca.is_file():
        raise ValueError("Для этого сервера требуется восстановить сертификат локального центра из резервной копии")
    leaf, key = tls / "server.crt", tls / "server.key"
    names = ""
    if leaf.exists():
        run("openssl", "verify", "-no_check_time", "-CAfile", str(ca), str(leaf))
        if not key.is_file():
            raise ValueError("Восстановите ключ сертификата локального брокера")
        names = subprocess.check_output(["openssl", "x509", "-in", str(leaf), "-noout", "-ext", "subjectAltName"],
                                        text=True, timeout=8)
    if f"DNS:{address}" not in {value.strip() for value in names.partition("\n")[2].split(",")}:
        with tempfile.TemporaryDirectory(dir=directory) as tmp:
            folder = Path(tmp)
            csr, ext, signed = folder/"server.csr", folder/"extensions", folder/"server.crt"
            ext.write_text("basicConstraints=CA:FALSE\nkeyUsage=digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n"
                           f"subjectAltName=DNS:broker,IP:{address},DNS:{address}\n")
            signing_key = key if key.is_file() else folder/"server.key"
            if signing_key != key:
                run("openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(signing_key))
            run("openssl","req","-new","-subj","/CN=broker","-key",str(signing_key),"-out",str(csr))
            run("openssl","x509","-req","-in",str(csr),"-CA",str(ca),"-CAkey",str(root_key),"-CAcreateserial",
                "-days","825","-sha256","-extfile",str(ext),"-out",str(signed))
            run("openssl","verify","-no_check_time","-CAfile",str(ca),"-verify_ip",str(address),str(signed))
            run("openssl","verify","-no_check_time","-CAfile",str(ca),"-verify_hostname",str(address),str(signed))
            if signing_key != key:
                os.replace(signing_key, key)
            os.chmod(signed,0o644)
            os.replace(signed, leaf)
    run("openssl","verify","-no_check_time","-CAfile",str(ca),"-verify_ip",str(address),str(leaf))
    os.chmod(root_key,0o600)
    for public in (ca,leaf): os.chmod(public,0o644)
    os.chown(key,0,1883)
    os.chmod(key,0o640)
    os.chmod(tls,0o755)
    return ca.read_text()


def main():
    parser = argparse.ArgumentParser(description="Локальный MQTTS для Grovika и Zigbee2MQTT")
    parser.add_argument("--device", action="append", default=[])
    parser.add_argument("--connector", type=Path)
    parser.add_argument("--network")
    parser.add_argument("--requests", action="store_true")
    args=parser.parse_args()
    if os.geteuid() or not all(re.fullmatch(r"GROVIKA_[0-9A-F]{6,12}",s) for s in args.device):
        parser.error("Требуются root и идентификаторы серийных Grovika")
    lock=(ROOT/".configure-mqtt.lock").open("a")
    fcntl.flock(lock,fcntl.LOCK_EX)
    envfile=ROOT/".env"
    env=dict(line.split("=",1) for line in envfile.read_text().splitlines() if line and not line.startswith("#"))
    args.network=args.network or env.get("LOCAL_ZIGBEE_NETWORK","smarthome_default")
    address=ipaddress.IPv4Address(env["LOCAL_LAN_IP"])
    if not address.is_private or not re.fullmatch(r"[A-Za-z0-9_.-]+",args.network): parser.error("Проверьте сеть установки")
    os.umask(0o077)
    directory=ROOT/"broker"
    directory.mkdir(exist_ok=True)
    ca=certificates(directory,address)
    credentials=directory/"clients.json"
    clients=json.loads(credentials.read_text()) if credentials.exists() else {"devices":{},"backend":secrets.token_urlsafe(32)}
    requests=directory/"requests"
    requests.mkdir(exist_ok=True)
    os.chown(requests,0,65534)
    os.chmod(requests,0o730)
    pending=[]
    modes=clients.setdefault("modes",{})
    if args.requests:
        for request in sorted(requests.iterdir(),key=lambda p:p.lstat().st_mtime_ns):
            name=re.fullmatch(r"(GROVIKA_[0-9A-F]{6})\.(autonomous|reliability)",request.name)
            if request.is_symlink() or not request.is_file() or request.stat().st_size or not name:
                continue
            device,mode=name.groups()
            args.device.append(device)
            modes[device]=mode
            pending.append(request)
        if not pending: return
    for device in args.device: clients["devices"].setdefault(device,secrets.token_urlsafe(32))
    if args.connector:
        env["LOCAL_CONNECTOR_SOURCE"]=str(args.connector.resolve(strict=True))
        image=env.get("CONNECTOR_IMAGE","growerhub-zigbee-connector:0.2.5")
        image_dir=subprocess.check_output(["docker","image","inspect","--format","{{.Config.WorkingDir}}",image],text=True,timeout=8).strip()
        if not re.fullmatch(r"/(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+",image_dir):
            parser.error("У образа коннектора нет рабочего каталога приложения")
        env["LOCAL_CONNECTOR_CODE_PATH"]=image_dir+"/connector.mjs"
        original=json.loads(args.connector.read_text())
        user=original["cloud"]["username"]
        if not re.fullmatch(r"[A-Za-z0-9_-]{1,96}",user) or original["cloud"]["base_topic"]!="gh/z2m/"+user:
            parser.error("Проверьте персональную тему этого координатора")
        old=clients.get("relay")
        if old and old["username"]!=user: parser.error("Установка уже настроена для другого координатора")
        clients["relay"]={"username":user,"password":old["password"] if old else secrets.token_urlsafe(32)}
        relay={**clients["relay"],"host":"broker","port":1883,"client_id":user,"base_topic":"gh/z2m/"+user,"transport":"docker"}
        local={**original["local"],"client_id":"farm-local-"+user}
        config={"v":1,"forward_commands":env.get("LOCAL_OBSERVE_ONLY","true").lower()=="false","local":local,"cloud":relay}
        if env.get("LOCAL_GATE_GENERATION"):
            config["authority"]={"side":"local","file":"/run/farm-authority/owner.json","generation":env["LOCAL_GATE_GENERATION"]}
        write(directory/"connector.json",json.dumps(config),0o440,1000)
    write(credentials,json.dumps(clients))
    profiles=directory/"profiles"
    profiles.mkdir(exist_ok=True)
    os.chmod(profiles,0o750); os.chown(profiles,0,65534)
    acl=["user local_backend","topic read gh/dev/+/state","topic read gh/dev/+/state/#","topic read gh/dev/+/events","topic read gh/z2m/#"]
    active=env.get("LOCAL_OBSERVE_ONLY","true").lower()=="false"
    if active: acl.extend(["topic write gh/dev/+/cmd","topic write gh/z2m/+/+/set","topic write gh/z2m/+/bridge/request/#"])
    users={"local_backend":clients["backend"]}
    if "relay" in clients:
        user=clients["relay"]["username"]
        users[user]=clients["relay"]["password"]
        acl.extend(["","user "+user,"topic write gh/z2m/"+user+"/bridge/relay/#","topic write gh/z2m/"+user+"/bridge/state"])
        if active: acl.append("topic read gh/z2m/"+user+"/#")
    for device,password in clients["devices"].items():
        users[device]=password
        acl.extend(["","user "+device,"topic read gh/dev/"+device+"/cmd","topic write gh/dev/"+device+"/state",
                    "topic write gh/dev/"+device+"/state/#","topic write gh/dev/"+device+"/events"])
        profile={"v":1,"mode":modes.get(device,"reliability"),"device_id":device,"host":str(address),"port":8883,"password":password,"ca":ca,"revision":0}
        write(profiles/(device+".json"),json.dumps(profile),0o440,65534)
    access=directory/"access"
    access.mkdir(exist_ok=True)
    os.chmod(access,0o755)
    write(access/"acl","\n".join(acl)+"\n",0o640,1883)
    with tempfile.TemporaryDirectory(dir="/run") as temp:
        plain=Path(temp)/"passwords"
        write(plain,"".join(k+":"+v+"\n" for k,v in users.items()))
        run("docker","run","--rm","--network","none","--user","0:0","-v",temp+":/credentials",
            env.get("MOSQUITTO_IMAGE","eclipse-mosquitto:2"),"mosquitto_passwd","-U","/credentials/passwords")
        write(access/"passwords",plain.read_text(),0o640,1883)
    env.update(LOCAL_MQTT_HOST="broker",LOCAL_MQTT_PORT="1883",LOCAL_MQTT_USER="local_backend",LOCAL_MQTT_PASSWORD=clients["backend"],LOCAL_ZIGBEE_NETWORK=args.network)
    write(envfile,"".join(k+"="+v+"\n" for k,v in env.items()))
    if pending:
        run("docker","compose","kill","--signal","SIGHUP","broker")
        for request in pending: request.unlink(missing_ok=True)
    print("Локальные реквизиты сохранены. Профили устройств находятся в каталоге broker/profiles.")


if __name__=="__main__":
    main()
