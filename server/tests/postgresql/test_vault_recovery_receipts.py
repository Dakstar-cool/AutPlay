"""Pending owner requests can reuse saved evidence, never resurrect withdrawn entries."""

from collections import Counter
from importlib import import_module
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.external_collections import CollectionReader
from autplay.adapters.postgresql.models import JobRow, UserTrackPreferenceRow
from autplay.application.external_collections import ExternalCollections
from sqlalchemy import select

from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def test_local_source_requires_active_request_and_rechecks_likes(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[3] / "tools"))
    cli = import_module("recover_vault")

    engine, sessions, actor, track, _ = setup(database_url)
    try:
        owner = actor.user_id
        service = ExternalCollections(
            sessions,
            CollectionReader(
                Mock(
                    return_value={
                        "result": {
                            "title": "test",
                            "trackCount": 1,
                            "tracks": [
                                {
                                    "track": {
                                        "id": "45",
                                        "artists": [{"name": "Artist"}],
                                        "title": "Saved",
                                        "durationMs": 180000,
                                    }
                                }
                            ],
                        }
                    }
                )
            ),
        )
        operation = uuid4()
        page = service.start(
            owner,
            operation,
            "https://music.yandex.ru/users/test/playlists/8",
            favorites=True,
            new_copy=False,
        )
        service.confirm(owner, operation, page["revision"])
        publish_audio(sessions, actor, track)
        with sessions.begin() as s:
            job = s.scalars(select(JobRow).where(JobRow.job_type == "music.collection.track")).one()
            job.state = "CANCELLED"
            job.checkpoint = {
                "candidates": [
                    {
                        "candidate_id": "provider:42",
                        "title": "Saved",
                        "artist": "Artist",
                        "duration_ms": 180000,
                    }
                ]
            }
            s.flush()
            assert not cli.requests(s, owner, False, Counter())
            assert not cli.requests(s, uuid4(), True, Counter())
            key = cli.key_for("provider:42")
            expected = cli.requests(s, owner, True, Counter())
            assert len(expected[key]) == 1
            assert expected[key][0].cancelled
            assert cli.requests(s, owner, True, Counter(), expected[key]) == expected
            s.get_one(UserTrackPreferenceRow, expected[key][0].ref).preference = "NEUTRAL"
            s.flush()
            assert not cli.requests(s, owner, True, Counter(), expected[key])
            assert job.state == "CANCELLED"
            assert (
                cli.recover_files(sessions, uuid4(), Path("unused"), None, True, 1)["processed"]
                == 0
            )
    finally:
        engine.dispose()
