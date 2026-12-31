"""Local PCM, real database and exported provider observations, with no network."""

import io
import json
import wave
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from typing import Any
from uuid import uuid4

import pytest
from autplay.application.preservation_archive import archive_report
from autplay.application.preservation_origin import record_print
from psycopg import Connection
from sqlalchemy import text
from sqlalchemy.exc import DBAPIError

from . import test_preservation_archive
from .conftest import DatabaseHarness
from .identity_factory import insert_user

archive_stand = test_preservation_archive.stand
Stand = test_preservation_archive.Stand


def _signal(half_period: int) -> bytes:
    data = io.BytesIO()
    with wave.open(data, "wb") as stream:
        stream.setparams((1, 2, 8000, 0, "NONE", "NONE"))
        stream.writeframes(
            b"".join(
                (4000 if i // half_period % 2 else -4000).to_bytes(2, "little", signed=True)
                for i in range(16000)
            )
        )
    return data.getvalue()


def test_stable_object_acoustic_history_a_b_a(archive_stand: Stand) -> None:
    a = archive_stand
    for index, period in enumerate([8, 8, 19, 19, 8]):
        a.file.write_bytes(_signal(period))
        a.catalog(
            a.track(uploaded_at="2011-03-05", provider="youtube", provider_object_id="a1234567890")
        )
        a.scan()
        versions = a.report()["versions"]
        latest = versions[-1]
        history = latest["fingerprint_history"]
        assert len(history) == [1, 1, 2, 2, 3][index]
        assert latest["audio_changed"] is (index >= 2)
        assert latest["needs_review"] is (index >= 2)
        assert not a.jobs() and not a.objects()
    first, second, third = history
    assert first["digest"] == third["digest"] != second["digest"]
    assert first["last_seen"] > first["first_seen"]
    assert {h["uploaded_at"] for h in history} == {"2011-03-05"}
    assert all(h["source"] == "youtube" and h["object_id"] == "a1234567890" for h in history)
    assert len([r for r in a.report()["changes"] if r["change"] == "audio_changed"]) == 2
    with a.sessions.begin() as s:
        record_print(
            s,
            a.owner,
            latest["event"],
            latest["revision"],
            {**latest["metadata"], "acoustic_algorithm": "future-v2"},
        )
        updated = archive_report(s, a.owner)["versions"][-1]
        assert not updated["fingerprint_history"][-1]["changed"]
        assert archive_report(s, uuid4())["versions"] == []


def _write_config(a: Stand, owner: str) -> None:
    (a.root / "search.json").write_text(
        json.dumps(dict(owner=owner, providers=["youtube", "apple"]))
    )


def _expire(a: Stand) -> None:
    with a.sessions.begin() as s:
        s.execute(
            text(
                "UPDATE discovery.preservation_origin SET next_attempt=now() "
                "WHERE owner=:owner AND source='youtube'"
            ),
            dict(owner=a.owner),
        )


def test_exports_are_advisory_survive_failure_and_do_not_authorize(
    archive_stand: Stand,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    a = archive_stand
    a.mode.write_text("enabled")
    a.file.write_bytes(_signal(9))
    a.catalog(a.track(version="Original", allow_vault=False))
    youtube = a.root / "videos.json"
    apple = a.root / "apple.json"
    for name, file in (("YOUTUBE", youtube), ("APPLE", apple)):
        monkeypatch.setenv("AUTPLAY_PRESERVATION_" + name + "_EXPORT", str(file.resolve()))

    def candidate(key: str, **fields: Any) -> dict[str, Any]:
        return dict(artist="Artist", title="Song", object_id=key, **fields)

    rows = [
        candidate(
            "a1234567890",
            version="Remaster",
            uploaded_at="1998-01-01",
            acoustic_algorithm="spectrum-v1",
            acoustic_hash="f" * 64,
        ),
        candidate(
            "b1234567890",
            version="Original",
            upload_date="20120802",
            acoustic_algorithm="spectrum-v1",
            acoustic_hash="a" * 64,
        ),
        candidate("c1234567890", published_at="1997-01-01"),
    ]
    youtube.write_text(json.dumps(rows))
    apple.write_text(json.dumps([candidate("12345", release_date="1986-02-01")]))
    _write_config(a, str(uuid4()))
    a.scan()
    assert a.report()["versions"][0]["origin"]["status"] == "empty"
    _write_config(a, str(a.owner))
    a.watcher.tick([])
    [version] = a.report()["versions"]
    origin = version["origin"]
    assert origin["status"] == "earliest" and not origin["errors"]
    [winner] = [item for item in origin["candidates"] if item["selected"]]
    assert winner["object_id"] == "b1234567890" and winner["uploaded_at"] == "2012-08-02"
    assert len(version["fingerprint_history"]) == 1
    rows[0]["acoustic_hash"] = "e" * 64
    youtube.write_text(json.dumps(rows))
    a.scan()
    [again] = a.report()["versions"]
    assert len(again["fingerprint_history"]) == 1 and not again["audio_changed"]
    assert (
        again["fingerprint_history"][0]["last_seen"]
        > version["fingerprint_history"][0]["last_seen"]
    )
    youtube.write_text("invalid")
    a.watcher.tick([])
    assert a.report()["versions"][0]["origin"] == origin
    _expire(a)
    a.watcher.tick([])
    [cached] = a.report()["versions"]
    assert cached["origin"]["errors"] == ["youtube"]
    assert cached["origin"]["candidates"] == origin["candidates"]
    assert cached["fingerprint_history"] == again["fingerprint_history"]
    rows[1]["acoustic_hash"] = "b" * 64
    youtube.write_text(json.dumps(rows))
    a.scan()
    assert a.report()["versions"][0]["origin"]["errors"] == ["youtube"]
    _expire(a)
    a.watcher.tick([])
    [changed] = a.report()["versions"]
    assert changed["audio_changed"] and not changed["origin"]["errors"]
    assert [p["digest"] for p in changed["fingerprint_history"]] == ["a" * 64, "b" * 64]
    assert not a.jobs() and not a.objects()
    with a.sessions() as s:
        assert (
            s.scalar(
                text("SELECT count(*) FROM discovery.preservation_origin WHERE owner=:owner"),
                dict(owner=a.owner),
            )
            == 2
        )


@pytest.mark.usefixtures("replacement_owner")
@pytest.mark.parametrize("stop", ["pause", "disconnect", "remove", "demote", "disable", "delete"])
def test_check_access_again_before_each_query(
    archive_stand: Stand, monkeypatch: pytest.MonkeyPatch, stop: str
) -> None:
    a = archive_stand
    a.file.write_bytes(_signal(9))
    a.catalog(a.track(provider="apple", provider_object_id="12345", allow_vault=False))
    _write_config(a, str(a.owner))
    requested = []

    def search(provider: str, query: dict[str, Any]) -> list[dict[str, Any]]:
        assert query == {"artist": "Artist", "title": "Song"}
        requested.append(provider)
        if stop == "pause":
            a.mode.write_text("paused")
        elif stop == "disconnect":
            (a.root / "search.json").unlink()
        else:
            updates = {
                "remove": "UPDATE discovery.preservation_version SET removed_at=now() "
                "WHERE owner=:owner",
                "demote": "UPDATE account.user_account SET role='ADMIN' WHERE user_id=:owner",
                "disable": "UPDATE account.user_account SET status='DISABLED' WHERE user_id=:owner",
                "delete": "UPDATE account.user_account SET deleted_at=now() WHERE user_id=:owner",
            }
            with a.sessions.begin() as s:
                s.execute(text(updates[stop]), dict(owner=a.owner))
        return [
            dict(
                **query,
                source=provider,
                version="Remaster",
                object_id="12345",
                acoustic_algorithm="spectrum-v1",
                acoustic_hash="a" * 64,
            )
        ]

    monkeypatch.setattr("autplay.application.preservation_origin.search", search)
    a.scan()
    assert requested == ["apple"]
    [version] = a.report()["versions"]
    if stop in {"pause", "disconnect"}:
        assert len(version["fingerprint_history"]) == 1
    else:
        assert not version.get("fingerprint_history")
        with a.sessions() as s:
            assert (
                s.scalar(
                    text("SELECT count(*) FROM discovery.preservation_origin WHERE owner=:owner"),
                    dict(owner=a.owner),
                )
                == 0
            )
    assert not a.jobs() and not a.objects()


def test_identical_provider_ids_are_private_and_downgrade_preserves_history(
    archive_stand: Stand,
    database_url: str,
    database_connection: Connection[Any],
    database_harness: DatabaseHarness,
    database_name: str,
) -> None:
    a = archive_stand
    other = insert_user(database_connection, role="OWNER")
    database_connection.commit()
    b = Stand(database_url, other, a.root / "other")
    try:
        for index, owner in enumerate((a, b)):
            owner.file.write_bytes(_signal(8 + index * 9))
            owner.catalog(
                owner.track(
                    provider="youtube",
                    provider_object_id="x1234567890",
                    uploaded_at=f"201{index}-01-01",
                )
            )
            owner.scan()
        with pytest.raises(DBAPIError, match="Refusing to erase origin or fingerprint history"):
            database_harness.downgrade(database_name, "0105_preservation_archive")
        for index, owner in enumerate((a, b)):
            [version] = owner.report()["versions"]
            [item] = version["origin"]["candidates"]
            assert item["uploaded_at"] == f"201{index}-01-01" and item["selected"]
            [entry] = version["fingerprint_history"]
            assert entry["digest"] == version["metadata"]["acoustic_hash"]
            assert not entry["changed"] and not version["audio_changed"]
    finally:
        b.engine.dispose()


def test_remote_replacement_with_unchanged_retained_file(
    archive_stand: Stand,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    a = archive_stand
    a.file.write_bytes(_signal(8))
    a.catalog(
        a.track(provider="youtube", provider_object_id="z1234567890", uploaded_at="2011-03-05")
    )
    a.scan()
    digest = a.report()["versions"][0]["metadata"]["acoustic_hash"]
    export = a.root / "youtube.json"
    monkeypatch.setenv("AUTPLAY_PRESERVATION_YOUTUBE_EXPORT", str(export))
    (a.root / "search.json").write_text(json.dumps(dict(owner=str(a.owner), providers=["youtube"])))
    for index, current in enumerate((digest, "b" * 64, "b" * 64, digest)):
        export.write_text(
            json.dumps(
                [
                    dict(
                        artist="Artist",
                        title="Song",
                        version="Remaster",
                        object_id="z1234567890",
                        uploaded_at="2011-03-05",
                        acoustic_algorithm="spectrum-v1",
                        acoustic_hash=current,
                    )
                ]
            )
        )
        a.scan()
        [version] = a.report()["versions"]
        history = version["fingerprint_history"]
        assert [p["digest"] for p in history if not p.get("exported")] == [digest]
        remote = [p["digest"] for p in history if p.get("exported")]
        assert len(remote) == (1, 2, 2, 3)[index]
        assert version["audio_changed"] is (index > 0)
        assert version["origin"]["status"] == ("earliest" if current == digest else "conflict")
    assert remote == [digest, "b" * 64, digest]
    assert not a.jobs() and not a.objects()


def test_parallel_observations_create_only_one_transition(archive_stand: Stand) -> None:
    a = archive_stand
    a.file.write_bytes(_signal(8))
    a.catalog(a.track(uploaded_at="2011-03-05"))
    a.scan()
    [version] = a.report()["versions"]
    barrier = Barrier(2)

    def observe() -> None:
        with a.sessions.begin() as s:
            s.execute(text("SET LOCAL lock_timeout='5s'"))
            barrier.wait(timeout=10)
            record_print(
                s,
                a.owner,
                version["event"],
                version["revision"],
                {**version["metadata"], "acoustic_hash": "f" * 64},
            )

    with ThreadPoolExecutor(max_workers=2) as pool:
        first, second = pool.submit(observe), pool.submit(observe)
        first.result(timeout=15)
        second.result(timeout=15)
    [updated] = a.report()["versions"]
    [before, after] = updated["fingerprint_history"]
    assert before["digest"] != after["digest"] == "f" * 64
    assert after["changed"] and updated["audio_changed"]
