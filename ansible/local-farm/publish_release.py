import base64
import datetime as dt
import grp
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
import tempfile
import zipfile


def live(kind):
    base = Path("/opt/growerhub/releases", kind).resolve(strict=True)
    target = Path("/opt/growerhub/current", kind).resolve(strict=True)
    if target.parent != base or not re.fullmatch("[0-9a-f]{40}", target.name):
        raise ValueError("Unexpected cloud release")
    return target


def main():
    backend, web = live("backend"), live("frontend")
    root = Path("/var/lib/growerhub-local-releases")
    current = root / "latest.json"
    old = json.loads(base64.b64decode(json.loads(current.read_text())["manifest"])) if current.exists() else {}
    key = hashlib.sha256((backend.name + "/" + web.name).encode()).hexdigest()
    if old.get("id") == key:
        return
    jar = backend / "app.jar"
    if jar.is_symlink() or not jar.is_file():
        raise ValueError("Missing released backend")
    with zipfile.ZipFile(jar) as app:
        if "BOOT-INF/classes/ru/growerhub/backend/api/FarmReleaseController.class" not in app.namelist():
            return
    if not (web / "app/index.html").is_file() or not (web / "local-runtime.json").is_file():
        return
    support = json.loads((web / "local-runtime.json").read_text())
    if support.get("format") != 1:
        return
    with tempfile.TemporaryDirectory(dir=root) as temporary:
        tmp = Path(temporary)
        bundle = tmp / "application.tgz"
        with tarfile.open(bundle, "w:gz", compresslevel=3) as archive:
            archive.add(jar, "app.jar", recursive=False)
            for entry in sorted(web.rglob("*")):
                relative = entry.relative_to(web)
                if entry.is_symlink() or any(part.startswith(".") for part in relative.parts):
                    continue
                if entry.is_file() and entry.resolve().is_relative_to(web):
                    archive.add(entry, str(Path("web") / relative), recursive=False)
        now = dt.datetime.now(dt.timezone.utc)
        sequence = old.get("sequence", 0) + 1
        with bundle.open("rb") as payload:
            checksum = hashlib.file_digest(payload, "sha256").hexdigest()
        manifest = dict(format=1, id=key, version=f"{now:%Y.%m.%d}.{sequence}", sequence=sequence,
                        publishedAt=now.isoformat(), size=bundle.stat().st_size, sha256=checksum,
                        backend=backend.name, frontend=web.name)
        raw = tmp / "manifest"
        raw.write_bytes(json.dumps(manifest, separators=(",", ":")).encode())
        signing_key = Path(os.environ["CREDENTIALS_DIRECTORY"], "signing.pem")
        signature = subprocess.check_output(["openssl", "pkeyutl", "-sign", "-rawin", "-inkey", str(signing_key), "-in", str(raw)], timeout=10)
        envelope = tmp / "latest.json"
        envelope.write_text(json.dumps(dict(manifest=base64.b64encode(raw.read_bytes()).decode(),
                                            signature=base64.b64encode(signature).decode())))
        if (backend, web) != (live("backend"), live("frontend")):
            return
        for path in (bundle, envelope):
            os.chown(path, -1, grp.getgrnam("growerhub").gr_gid)
            path.chmod(0o640)
            with path.open("rb") as stream: os.fsync(stream.fileno())
        bundle.replace(root / (key + ".tgz"))
        envelope.replace(current)
        print("Published local release", manifest["version"], checksum)


if __name__ == "__main__":
    main()
