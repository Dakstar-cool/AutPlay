"""Print an owner-scoped Vault reconciliation as JSON."""

import argparse
import json
from collections import Counter
from uuid import UUID

from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session

from autplay.application.preservation_inventory import archived_inventory, inventory
from autplay.runtime.settings import load_api_settings


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--owner", required=True, type=UUID)
    args = parser.parse_args()
    engine = create_engine(load_api_settings().database_url.get_secret_value())
    try:
        with Session(engine) as session:
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
            rows = inventory(session, args.owner)
            originals = archived_inventory(session, args.owner)
        report = {
            "owner": args.owner,
            "tracks": len(rows),
            "objects": len({row["vault_object_id"] for row in rows} - {None}),
            "files": Counter(row["file_status"] for row in rows),
            "editions": Counter(row["edition_status"] for row in rows),
            "entries": rows,
            "original_objects": len(originals),
            "originals": originals,
        }
        print(json.dumps(report, default=str))
    finally:
        engine.dispose()


if __name__ == "__main__":
    main()
