"""Prepare the installer-owned PostgreSQL credentials inside the Linux release image."""

import fcntl
import os
import re
import secrets
import sys
import tempfile
from pathlib import Path


def publish(path: Path, value: str) -> None:
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as handle:
        temporary = Path(handle.name)
        try:
            handle.write((value + "\n").encode("ascii"))
            handle.flush()
            os.fchmod(handle.fileno(), 0o444)
            os.fsync(handle.fileno())
            os.replace(temporary, path)
            directory = os.open(path.parent, os.O_RDONLY)
            try:
                os.fsync(directory)
            finally:
                os.close(directory)
        finally:
            temporary.unlink(missing_ok=True)


def prepare(root: Path) -> None:
    password_file = root / "postgres-password.txt"
    url_file = root / "database-url.txt"
    with (root / ".prepare.lock").open("a+b") as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        if not password_file.exists():
            if url_file.exists():
                raise SystemExit("DATABASE_SECRET_STATE_INCOMPLETE")
            publish(password_file, secrets.token_hex(32))
        password = password_file.read_text(encoding="ascii").strip()
        if not re.fullmatch(r"[a-f0-9]{64}", password):
            raise SystemExit("DATABASE_SECRET_STATE_INVALID")
        url = f"postgresql+psycopg://autplay:{password}@postgres:5432/autplay"
        if not url_file.exists():
            publish(url_file, url)
        elif url_file.read_text(encoding="ascii").strip() != url:
            raise SystemExit("DATABASE_SECRET_STATE_MISMATCH")


if __name__ == "__main__":
    prepare(Path(sys.argv[1]))
