"""Exercise the actual MusicBrainz parser against a controlled HTTP boundary."""

import hashlib
from contextlib import nullcontext
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.confirmed_edition import musicbrainz_reference
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    RecordingCanonicalVariantRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal
from autplay.domain.vault import OpaqueStorageKey, Sha256Digest
from sqlalchemy import select

from .test_resource_admission_runtime import AdmissionHarness
from .test_resource_admission_runtime import admission as admission


class Catalogue:
    def __init__(self) -> None:
        self.artist = uuid4()
        self.group = str(uuid4())
        self.credit = [{"artist": {"id": str(self.artist), "name": "Artist"}}]
        self.editions: dict[str, dict[str, Any]] = {}
        self.recordings: dict[str, dict[str, Any]] = {}
        self.http: list[str] = []
        self.reads: list[str] = []
        self.partial = False
        self.truncate = False
        self.today = datetime.now(UTC).date()

    def add(self, day: str = "1999-02-01", title: str = "Song") -> str:
        release = str(uuid4())
        self.editions[release] = {
            "id": release,
            "status": "Official",
            "title": "Album",
            "date": day,
            "release-group": {"id": self.group},
            "artist-credit": self.credit,
        }
        self.recordings[release] = {
            "id": str(uuid4()),
            "title": title,
            "length": 180000,
            "artist-credit": self.credit,
        }
        return release

    def json(self, url: str) -> dict[str, Any]:
        self.http.append(url)
        path = urlsplit(url).path.split("/")[-1]
        params = parse_qs(urlsplit(url).query)
        if path == "recording":
            return {
                "recordings": []
                if self.truncate
                else list(self.recordings.values())[
                    int(params["offset"][0]) : int(params["offset"][0]) + int(params["limit"][0])
                ],
                "recording-count": len(self.recordings),
            }
        if path == "release":
            releases = list(self.editions.values())
            if "query" in params:
                lower = self.today - timedelta(days=7)
                assert f"date:[{lower} TO {self.today}]" in params["query"][0]
                recent = [row for row in releases if row["date"] >= str(lower)]
                return {"releases": recent, "count": len(recent)}
            return {"releases": releases, "release-count": len(releases)}
        self.reads.append(path)
        track = {"id": path, "position": 1, "recording": self.recordings[path]}
        return {
            **self.editions[path],
            "media": [{"position": 1, "track-count": 2 if self.partial else 1, "tracks": [track]}],
        }


class Scenario:
    def __init__(self, harness: AdmissionHarness, tmp_path: Path) -> None:
        self.harness = harness
        self.owner = harness.actor()
        self.catalog = Catalogue()
        self.storage = FilesystemVaultStorage(tmp_path / "vault")
        self.cache = CatalogPageCache(harness.sessions, storage=lambda: self.storage)
        self.provider = MusicBrainzDiscoveryProvider(self.catalog)
        self.discovery = MusicDiscoveryService(lambda _: nullcontext(self.provider), self.cache)
        self.control = Mock()
        self.control.catalogue_available.return_value = True
        self.control.catalogue_receipts.return_value = None
        self.control.catalogue_progress.return_value = None
        self.service = CatalogDownloads(
            harness.sessions,
            self.discovery,
            Mock(),
            Mock(),
            catalogue_acquisition=self.control,
        )

    def save(self, release: str) -> OpaqueStorageKey:
        variant_id = self.harness.variant(self.owner)
        with self.harness.sessions.begin() as session:
            variant = session.get_one(AudioVariantRow, variant_id)
            variant.validation_status = "VALID"
            session.add(
                RecordingCanonicalVariantRow(
                    recording_id=variant.recording_id,
                    audio_variant_id=variant_id,
                    policy_version="owner-verified-upload-v1",
                    reason={"test": "discography"},
                )
            )
            mbid = self.catalog.recordings[release]["id"]
            musicbrainz_reference(session, "RECORDING", mbid).recording_id = variant.recording_id
            obj = session.get_one(VaultObjectRow, variant.vault_object_id)
            replica = session.scalars(
                select(VaultReplicaRow).where(
                    VaultReplicaRow.vault_object_id == obj.vault_object_id
                )
            ).one()
            payload = variant_id.bytes
            obj.sha256, obj.byte_size = hashlib.sha256(payload).digest(), len(payload)
            key = OpaqueStorageKey(str(variant_id))
            self.storage.create_staging(key)
            self.storage.write_chunk(
                key, offset=0, payload=payload, payload_sha256=Sha256Digest(obj.sha256)
            )
            committed = self.storage.commit_staging(key, self.storage.verify_staging(key))
            self.storage.cleanup_staging(key)
            replica.storage_key = committed.storage_key.value
            replica.verified_at = datetime.now(UTC)
            return committed.storage_key

    def start(self, actor: Principal, *, deep: bool = False) -> UUID:
        operation = uuid4()
        self.service.preview(
            actor, operation, "artist", self.catalog.artist, False, deep_check=deep
        )
        return operation

    def finish(self, actor: Principal, operation: UUID) -> dict[str, Any]:
        for _ in range(100):
            view = self.service.command(actor, operation, "advance")
            if view["phase"] == "preview":
                return view
        pytest.fail("Discography did not finish")

    def snapshot(self) -> dict[str, Any]:
        page = self.cache.saved(f"musicbrainz:discography-v1:{self.catalog.artist}")
        assert page is not None
        return page[0]


def test_twelve_cached_editions_one_new_download(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    s = Scenario(admission, tmp_path)
    owner, catalog = s.owner, s.catalog
    for _ in range(12):
        s.save(catalog.add())
    s.discovery.artist_overview(owner, catalog.artist, lambda _: None)
    catalog.http.clear()
    assert s.finish(owner, s.start(owner))["counts"]["vault"] == 12
    assert len(catalog.http) == len(catalog.reads) == 12  # Reused both complete overview pages.
    old = s.snapshot()
    catalog.http.clear()
    catalog.reads.clear()
    added = catalog.add(str(catalog.today), "Song (Live)")
    operation = s.start(owner)
    with patch.object(
        s.discovery, "discography_page", wraps=s.discovery.discography_page
    ) as adapter:
        with patch.object(
            s.cache, "download_availability", wraps=s.cache.download_availability
        ) as vault:
            s.service.command(owner, operation, "advance")
            vault.assert_called_once_with(owner.user_id, old["ids"])
            assert not catalog.http and not adapter.called
            view = s.finish(owner, operation)
        assert adapter.call_count == 4
        assert len(catalog.http) == 4 and catalog.reads == [added]
        assert view["discography"] == {"already": 12, "new": 1}
        assert view["counts"]["vault"] == 12 and view["counts"]["available"] == 1
        snapshot = s.snapshot()
        hits = sum(snapshot["editions"][key] == value for key, value in old["editions"].items())
        assert hits == 12
        assert not any(
            field in str(snapshot) for field in ("vault", "acquisition", "user_id", "candidate")
        )
        for _ in range(2):
            s.service.command(owner, operation, "start")
        s.service.command(owner, operation, "advance")
        s.control.submit_catalogue.assert_called_once()
        submitted = s.control.submit_catalogue.call_args.args[2]
        assert [item.recording for item in submitted] == [UUID(catalog.recordings[added]["id"])]
        print(
            f"discography: before_vault=0 adapter={adapter.call_count} hits={hits} "
            f"mock_http={len(catalog.http)} edition_reads={len(catalog.reads)} "
            f"queued={len(submitted)}"
        )


def test_late_reissue_and_missing_file_are_owner_scoped(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    s = Scenario(admission, tmp_path)
    owner, other = s.owner, admission.actor()
    original = s.catalog.add()
    key = s.save(original)
    assert s.finish(owner, s.start(owner))["counts"]["vault"] == 1
    s.catalog.reads.clear()
    late = s.catalog.add("1980-03-01", "Song (Live)")
    view = s.finish(other, s.start(other))
    assert view["counts"]["vault"] == 0 and view["counts"]["available"] == 2
    assert s.catalog.reads == [late]
    assert len(s.snapshot()["ids"]) == 2
    s.catalog.reads.clear()
    s.storage.quarantine_object(key, OpaqueStorageKey("missing"))
    view = s.finish(owner, s.start(owner))
    assert view["counts"]["vault"] == 0 and view["counts"]["available"] == 2
    assert s.catalog.reads == [original]
    s.catalog.reads.clear()
    s.finish(other, s.start(other, deep=True))
    assert set(s.catalog.reads) == {original, late}


def test_incomplete_edition_retry_and_concurrent_snapshot(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    s = Scenario(admission, tmp_path)
    owner = s.owner
    edition = s.catalog.add()
    s.finish(owner, s.start(owner))
    checkpoint = s.snapshot()
    s.catalog.editions[edition]["title"] = "Remastered"
    s.catalog.partial = True
    operation = s.start(owner)
    with pytest.raises(MusicError, match="music_discovery_unavailable"):
        s.finish(owner, operation)
    assert s.snapshot() == checkpoint
    s.catalog.partial = False
    s.finish(owner, operation)
    assert s.snapshot()["editions"][edition]["album"] == "Remastered"
    other = admission.actor()
    slower = s.start(other)
    s.service.command(other, slower, "advance")
    s.catalog.add()
    s.finish(owner, s.start(owner))
    latest = s.snapshot()
    s.finish(other, slower)
    assert s.snapshot() == latest
    s.catalog.reads.clear()
    del s.catalog.editions[edition], s.catalog.recordings[edition]
    s.finish(owner, s.start(owner))
    assert edition not in s.snapshot()["editions"]
    assert s.catalog.reads == list(s.catalog.editions)


def test_partial_and_shifting_recording_pages_keep_the_previous_checkpoint(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    s = Scenario(admission, tmp_path)
    owner, catalog = s.owner, s.catalog
    release = catalog.add()
    s.finish(owner, s.start(owner))
    checkpoint = s.snapshot()
    operation = s.start(owner)
    s.service.command(owner, operation, "advance")  # Owner availability.
    s.service.command(owner, operation, "advance")  # Date window.
    for _ in range(50):
        # Artist credits can include guest appearances on other artists' albums.
        del catalog.editions[catalog.add()]
    s.service.command(owner, operation, "advance")
    catalog.truncate = True
    with pytest.raises(MusicError, match="catalog_discography_incomplete"):
        s.service.command(owner, operation, "advance")
    assert s.snapshot() == checkpoint
    catalog.truncate = False
    del catalog.editions[catalog.add()]
    restarted = s.service.command(owner, operation, "advance")
    assert restarted["total"] == 0 and s.snapshot() == checkpoint
    view = s.finish(owner, operation)
    assert view["total"] == 52 and len(s.snapshot()["ids"]) == 52
    assert catalog.reads == [release]


def test_artist_id_and_recording_redirects_never_reuse_the_wrong_membership(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    s = Scenario(admission, tmp_path)
    actor, catalog = s.owner, s.catalog
    release = catalog.add()
    s.finish(actor, s.start(actor))
    new_recording = str(uuid4())
    catalog.recordings[release]["id"] = new_recording
    s.finish(actor, s.start(actor))
    assert s.snapshot()["ids"] == [new_recording]
    assert catalog.reads == [release, release]
    catalog.artist = uuid4()
    catalog.credit[0]["artist"]["id"] = str(catalog.artist)
    other_artist = s.finish(actor, s.start(actor))
    assert "discography" not in other_artist
    assert catalog.reads == [release, release, release]
