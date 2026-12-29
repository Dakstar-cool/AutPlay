"""Preview, publish or withdraw one owner's QA167 results from a trusted local run."""

import argparse
import json
import os
import sys
import time
from collections import Counter
from itertools import batched
from pathlib import Path
from typing import Any, TextIO
from uuid import UUID

from autplay.application.qa167_import import publish_batch
from autplay.domain.qa167 import CONFIRM, MODEL, verified_score
from sqlalchemy import create_engine, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session


def read_scores(stream: TextIO) -> list[dict[str, Any]]:
    """Check all scores and the final record before acquiring publication locks."""
    header = json.loads(stream.readline())
    if header != {"bundle": MODEL, "confirm": CONFIRM}:
        raise ValueError("Unexpected QA167 bundle")
    rows: list[dict[str, Any]] = []
    for line in stream:
        raw = json.loads(line)
        if "count" in raw:
            if not rows or raw != {"count": len(rows)} or stream.read(1):
                raise ValueError("Invalid QA167 count")
            if len({r["recording_id"] for r in rows}) != len(rows):
                raise ValueError("Duplicate recording")
            return rows
        rows.append(verified_score(raw))
    raise ValueError("Truncated QA167 input")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--owner", type=UUID, required=True)
    parser.add_argument("--withdraw", action="store_true")
    parser.add_argument("--apply", action="store_true", help="Commit in batches of 50")
    args = parser.parse_args()
    url, file = os.getenv("AUTPLAY_DATABASE_URL"), os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if bool(url) == bool(file):
        parser.error("Configure precisely one database URL source")
    rows = read_scores(sys.stdin)
    counts: Counter[str] = Counter()
    engine = create_engine(url or Path(str(file)).read_text().strip(), hide_parameters=True)
    try:
        for index, batch in enumerate(batched(rows, 50, strict=False), 1):
            for attempt in range(6):
                try:
                    with Session(engine) as session, session.begin():
                        if not args.apply:
                            session.execute(text("SET TRANSACTION READ ONLY"))
                        session.execute(text("SET LOCAL lock_timeout='2500ms'"))
                        session.execute(text("SET LOCAL statement_timeout='5s'"))
                        result = publish_batch(
                            session,
                            args.owner,
                            list(batch),
                            apply=args.apply,
                            withdraw=args.withdraw,
                        )
                    break
                except OperationalError as error:
                    # The normal sync publisher may still own the transaction lock.
                    # Retry only a rolled-back batch, after releasing all our locks.
                    if (
                        getattr(error.orig, "sqlstate", None) not in {"55P03", "40P01"}
                        or attempt == 5
                    ):
                        raise
                    counts["lock_retries"] += 1
                    time.sleep(min(5.0, 0.5 * (2**attempt)))
            counts.update(result)
            if args.apply:
                if index % 50 == 0:
                    print(json.dumps({"committed_batches": index, **counts}), flush=True)
                time.sleep(0.06)
        print(
            json.dumps(
                {
                    "mode": "apply" if args.apply else "preview",
                    "withdraw": args.withdraw,
                    "total": len(rows),
                    **counts,
                }
            )
        )
    finally:
        engine.dispose()


if __name__ == "__main__":
    main()
