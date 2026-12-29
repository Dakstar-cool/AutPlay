"""Private stdin/stdout bridge in a one-shot or persistent Sona API process."""

import json
import os
import sys
from pathlib import Path
from typing import Any
from uuid import UUID

from autplay.application.qa167_import import pending_audio, publish_batch
from autplay.domain.qa167 import verified_score
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session


def publish_score(
    session: Session, owner: UUID, raw: dict[str, Any], *, apply: bool
) -> dict[str, int]:
    """Keep the private acoustic vector out of metadata and commit both writes together."""
    score = verified_score(raw)
    counts = publish_batch(session, owner, [score], apply=apply)
    if "qa167_embedding" not in raw or not (
        counts["eligible"] or counts["unchanged"] or counts["empty"]
    ):
        return dict(counts)

    # Older API installations remain usable without vector_profile.
    from autplay.adapters.postgresql.qa167_vectors import publish_vectors

    embedding = raw["qa167_embedding"]
    row = {
        "recording_id": score["recording_id"],
        "variant_id": score["audio_variant_id"],
        "input_sha256": score["input_sha256"],
        "model_sha256": score["model_sha256"],
        "profile_sha256": embedding["profile_sha256"],
        "vector": embedding["values"],
    }
    vectors = publish_vectors(session, owner, [row], apply=apply)
    if not (vectors["unchanged"] or vectors["applied" if apply else "eligible"]):
        # A committed tag without a vector would make this input disappear from pending_audio.
        raise ValueError("QA167 vector publication rejected")
    counts.update({f"vector_{key}": value for key, value in vectors.items()})
    return dict(counts)


def execute(bind: Any, owner: UUID, request: dict[str, Any]) -> dict[str, Any]:
    """Every request ends its own transaction before the reply or any GPU work."""
    with Session(bind) as session, session.begin():
        publish = request["action"] == "publish"
        if not publish:
            session.execute(text("SET TRANSACTION READ ONLY"))
        session.execute(text("SET LOCAL lock_timeout='650ms'"))
        session.execute(text("SET LOCAL statement_timeout='5s'"))
        if request["action"] == "pending":
            return {"tasks": pending_audio(session, owner, request["skip"])}
        if request["action"] in {"preview", "publish"}:
            return {"counts": publish_score(session, owner, request["score"], apply=publish)}
        raise ValueError("Invalid action")


def subscribe(connection: Any) -> bool:
    # Commit LISTEN before inspecting pending audio. A concurrent change is then
    # either visible to the scan, or queued as a wake-up (possibly both).
    from sqlalchemy.exc import DBAPIError

    try:
        with connection.begin():
            connection.exec_driver_sql("SET LOCAL statement_timeout='5s'")
            connection.exec_driver_sql("LISTEN autplay_qa167_vault")
    except DBAPIError as error:
        if error.connection_invalidated:
            raise
        return False
    return True


def wait_for_vault(connection: Any) -> bool:
    """Drain a packet of wake-ups. Only a fresh owner-scoped query can supply work."""
    if connection.in_transaction():
        raise RuntimeError("Cannot wait with an open transaction")
    driver = connection.connection.driver_connection
    batch = driver.notifies(timeout=30, stop_after=1)
    count = sum(1 for _ in batch)
    return bool(count)


def serve(connection: Any) -> None:
    import signal

    limit = 4 * 1024 * 1024
    owner = None
    listening = False
    scanned = False
    try:
        while True:
            # One request may be separated from its publication by a long
            # inference (up to 900s). Reap a detached exec even without EOF.
            signal.alarm(1050)
            raw = sys.stdin.buffer.readline(limit + 1)
            if not raw:
                return
            signal.alarm(37)
            if len(raw) > limit or not raw.endswith(b"\n"):
                raise ValueError("Broken QA167 framing")
            request = json.loads(raw)
            uid = UUID(request["owner"])
            if owner is not None and owner != uid:
                raise ValueError("Changed QA167 owner")
            owner = uid
            action = request["action"]
            if action == "wait":
                # When the pipe was replaced between scan and wait, rescan
                # immediately rather than sleeping on a new subscription.
                event = scanned and listening and wait_for_vault(connection)
                output = {"event": event, "rescan": not scanned}
                scanned = False
            else:
                if action == "pending" and not listening:
                    listening = subscribe(connection)
                output = execute(connection, owner, request)
                scanned = action == "pending" and not output["tasks"]
                if action == "pending":
                    output["listening"] = listening
            print(json.dumps(output, allow_nan=False), flush=True)
            del request, raw, output
    finally:
        signal.alarm(0)


def main() -> None:
    url, file = os.getenv("AUTPLAY_DATABASE_URL"), os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if bool(url) == bool(file):
        raise ValueError("Configure precisely one database URL source")
    persistent = sys.argv[1:] == ["--serve"]
    engine = create_engine(
        url or Path(str(file)).read_text().strip(),
        hide_parameters=True,
        connect_args={
            "connect_timeout": 5,
            "application_name": "autplay-qa167" if persistent else "autplay-qa167-once",
        },
    )
    try:
        if persistent:
            with engine.connect() as connection:
                serve(connection)
        else:
            request = json.load(sys.stdin)
            print(json.dumps(execute(engine, UUID(request["owner"]), request)))
    finally:
        engine.dispose()


if __name__ == "__main__":
    main()
