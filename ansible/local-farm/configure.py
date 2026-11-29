import argparse
import ipaddress
import os
import re
import secrets
import stat
from pathlib import Path


def main():
    parser = argparse.ArgumentParser(description="Первичная настройка локального GrowerHub")
    parser.add_argument("--address", type=ipaddress.IPv4Address, required=True)
    parser.add_argument("--port", type=int, default=8443)
    parser.add_argument("--cert", type=Path, required=True)
    parser.add_argument("--key", type=Path, required=True)
    parser.add_argument("--owner", default="owner@local.invalid")
    args = parser.parse_args()
    if not args.address.is_private or args.address.is_unspecified or args.address.is_multicast:
        parser.error("Нужен адрес домашней сети")
    if not 1 <= args.port <= 65535 or not re.fullmatch(r"[a-zA-Z0-9._+-]+@[a-zA-Z0-9.-]+", args.owner):
        parser.error("Проверьте порт и локальный логин владельца")
    paths = [p.resolve(strict=True) for p in (args.cert, args.key)]
    if any(not p.is_file() or not re.fullmatch(r"/[a-zA-Z0-9_./-]+", str(p)) for p in paths):
        parser.error("Требуются существующие файлы сертификата и ключа")
    directory = Path(__file__).resolve().parent
    target = directory / ".env"
    if target.exists():
        if not target.is_file() or target.is_symlink() or stat.S_IMODE(target.stat().st_mode) & 0o077:
            raise RuntimeError("Проверьте права существующего .env")
        print("Локальная конфигурация уже создана")
        return
    values = {
        "LOCAL_LAN_IP": str(args.address),
        "LOCAL_HTTPS_PORT": str(args.port),
        "LOCAL_PUBLIC_URL": f"https://{args.address}:{args.port}",
        "LOCAL_TLS_CERT": str(paths[0]),
        "LOCAL_TLS_KEY": str(paths[1]),
        "LOCAL_OWNER_EMAIL": args.owner,
        "LOCAL_OWNER_PASSWORD": secrets.token_urlsafe(24),
        "LOCAL_DB_PASSWORD": secrets.token_urlsafe(32),
        "LOCAL_SIGNING_KEY": secrets.token_urlsafe(48),
    }
    temporary = directory / f".env-{secrets.token_hex(8)}"
    try:
        fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as out:
            out.writelines(f"{key}={value}\n" for key, value in values.items())
            out.flush()
            os.fsync(out.fileno())
        os.link(temporary, target)
    finally:
        temporary.unlink(missing_ok=True)
    print("Конфигурация готова. Данные первого входа хранятся в локальном файле .env.")


if __name__ == "__main__":
    main()
