"""Preview one owner's inferred mood changes for explicit track references."""

import argparse
import json
import os
from pathlib import Path
from uuid import UUID

from autplay.application.mood_maintenance import maintain_moods
from sqlalchemy import create_engine
from sqlalchemy.orm import Session


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--owner", type=UUID, required=True)
    parser.add_argument(
        "--track", type=UUID, action="append", required=True, help="Repeat up to 100 times"
    )
    parser.add_argument("--version", type=int, required=True)
    parser.add_argument("--action", choices=("withdraw", "restore", "refresh"), required=True)
    parser.add_argument(
        "--apply", action="store_true", help="Commit the changes in one transaction"
    )
    args = parser.parse_args()
    url, file = os.getenv("AUTPLAY_DATABASE_URL"), os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if bool(url) == bool(file):
        parser.error("configure precisely one database URL source")
    engine = create_engine(url or Path(str(file)).read_text().strip())
    try:
        with Session(engine) as session, session.begin():
            result = maintain_moods(
                session,
                args.owner,
                args.track,
                version=args.version,
                action=args.action,
                apply=args.apply,
            )
        print(json.dumps({"mode": "apply" if args.apply else "preview", **result}))
    finally:
        engine.dispose()


if __name__ == "__main__":
    main()
