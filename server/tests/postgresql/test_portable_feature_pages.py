"""The legacy page, artist feeds and moments have independent cursors and quotas per page."""

from pathlib import Path
from typing import Any
from uuid import uuid4, uuid5

from autplay.entrypoints.portable_account_http import create_portable_account_router
from autplay.runtime.http import install_error_handlers
from fastapi import FastAPI, Request
from starlette.testclient import TestClient

from .test_portable_accounts import services
from .test_wave_activity_sync import _devices


def test_interleaved_account_feeds_paginate_independently(
    database_url: str, tmp_path: Path
) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        sender, receiver = _devices(account)
        owner = sender.user_id

        def authenticate(request: Request) -> None:
            request.state.principal = sender if request.method == "POST" else receiver

        app = FastAPI()
        install_error_handlers(app)
        app.include_router(create_portable_account_router(account, authenticated=authenticate))
        path = "/portable-accounts/records"
        artist = f"mb:{uuid4()}"
        heart = {
            "record_id": str(uuid5(owner, "autplay:portable-artist-preference:v1:" + artist)),
            "kind": "ARTIST_PREFERENCE",
            "document": {
                "version": 1,
                "updated_at_ms": 1,
                "artist_key": artist,
                "name": "Artist",
                "liked": True,
            },
        }
        rule = {
            "record_id": str(uuid5(owner, "artist-exclusion:" + artist)),
            "kind": "ARTIST_EXCLUSION",
            "document": {"version": 1, "artist_id": artist, "counter": 1, "excluded": True},
        }
        mixed: list[dict[str, Any]] = [rule, heart]
        for index in range(33):
            shared = {"version": 1, "name": f"List {index}", "updated_at_ms": 1, "deleted": False}
            mixed.append(
                {
                    "record_id": str(uuid4()),
                    "kind": "MOMENT_LIST",
                    "document": dict(shared, mode="SETS", rest_seconds=60),
                }
            )
            mixed.append(
                {
                    "record_id": str(uuid4()),
                    "kind": "PLAYLIST",
                    "document": dict(shared, description=None),
                }
            )

        with TestClient(app) as client:
            for start in range(0, len(mixed), 32):
                batch = mixed[start : start + 32]
                post = client.post(path, json={"account_id": str(owner), "records": batch})
                assert post.status_code == 200
                assert post.json()["accepted"] == [r["record_id"] for r in batch]
                if start == 0:
                    assert post.json()["artist_exclusions"] == [rule]
                else:
                    assert "artist_exclusions" not in post.json()

            for source, expected in (("records", mixed[3::2]), ("moments_v1", mixed[2::2])):
                params = {} if source == "records" else {"source": source}
                page = client.get(path, params=params)
                assert page.headers["X-AutPlay-Moments"] == "1"
                assert page.headers["X-AutPlay-Artist-Exclusions"] == "1"
                first = page.json()
                assert first["records"] == expected[:32]
                cursor = first["cursor"]
                assert first["next"] == cursor and cursor["id"] == expected[31]["record_id"]
                params.update(after_id=cursor["id"], after_time=cursor["time"])
                last = client.get(path, params=params).json()
                assert last["records"] == expected[32:] and last["next"] is None

            for source, record in (("artist_exclusions", rule), ("artist_preferences", heart)):
                result = client.get(path, params={"source": source}).json()
                assert result["records"] == [record] and result["next"] is None
            invalid = client.get(path, params={"source": "moments_v1,artist_exclusions"})
            assert invalid.status_code == 400
            assert invalid.json()["error"]["code"] == "account_request_invalid"
    finally:
        engine.dispose()
