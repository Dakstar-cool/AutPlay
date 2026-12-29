"""An owner's QA167 annotation travels through both bootstrap and incremental sync."""

from uuid import uuid4

from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.application.qa167_import import pending_audio, publish_batch
from autplay.domain.qa167 import MODEL
from sqlalchemy import text

from .test_mood_maintenance import synced
from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def test_publish_wave_and_withdraw_only_matching_annotation(database_url: str) -> None:
    engine, sessions, principal, ref_id, service = setup(database_url)
    owner = principal.user_id
    try:
        variant = publish_audio(sessions, principal, ref_id)
        with sessions.begin() as s:
            recording, digest = s.execute(
                text("""
                SELECT recording_id, encode(o.sha256,'hex') FROM vault.audio_variant v
                JOIN vault.vault_object o USING(vault_object_id) WHERE audio_variant_id=:id
                """),
                {"id": variant},
            ).one()
        item = {
            "recording_id": str(recording),
            "audio_variant_id": str(variant),
            "model_sha256": MODEL,
            "input_sha256": digest,
            "analysis_mode": "full",
            "tags": ["rock"],
            "waves": ["g.rock"],
        }
        with sessions.begin() as s:
            assert pending_audio(s, owner, [digest]) == []
            assert pending_audio(s, uuid4(), []) == []
            assert pending_audio(s, owner, [])[0]["input_sha256"] == digest
            assert publish_batch(s, owner, [item])["eligible"] == 1
            assert publish_batch(s, uuid4(), [item], apply=True)["unavailable"] == 1
            for key, wrong in (("input_sha256", "0" * 64), ("audio_variant_id", str(uuid4()))):
                bad = {**item, key: wrong}
                assert publish_batch(s, owner, [bad], apply=True)["stale"] == 1
            assert s.get(TrackMetadataRow, ref_id) is None
        for expected in (1, 0):
            with sessions.begin() as s:
                assert publish_batch(s, owner, [item], apply=True)["applied"] == expected
        view = service.get(principal, ref_id)
        assert view["qa167_v1"]["tags"] == ["rock"]
        assert "input_sha256" not in view["qa167_v1"]
        assert view["fields"] == {}
        synced(sessions, owner, ref_id, view)
        with sessions.begin() as s:
            assert pending_audio(s, owner, []) == []
            other = {**item, "analysis_mode": "segmented"}
            assert publish_batch(s, owner, [other], apply=True, withdraw=True)["protected"] == 1
            assert publish_batch(s, owner, [item], apply=True, withdraw=True)["applied"] == 1
        withdrawn = service.get(principal, ref_id)
        assert "qa167_v1" not in withdrawn
        assert withdrawn["revision"] == view["revision"] + 1
        synced(sessions, owner, ref_id, withdrawn)
        with sessions.begin() as s:
            assert pending_audio(s, owner, []) == []
    finally:
        engine.dispose()
