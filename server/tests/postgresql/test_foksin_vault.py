"""Offline catalogue -> acquisition worker -> filesystem Vault -> authorized readback."""

from __future__ import annotations

import hashlib
import io
import json
import math
import os
import struct
import time
import wave
from contextlib import nullcontext
from datetime import datetime
from pathlib import Path
from typing import Any, TypedDict, cast
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.internet_music import InternetMusicProvider
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.internet_acquisition import PostgresInternetAcquisitionRepository
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    CatalogDownloadRow,
    InternetAcquisitionRow,
    LibraryEntryRow,
    SyncEventRow,
    UploadSessionRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.adapters.postgresql.vault_uow import (
    SqlAlchemyVaultUnitOfWorkFactory,
    TransactionalIngestRepository,
)
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.catalogue_context import CatalogueContextService
from autplay.application.internet_acquisition import (
    ControlledInternetAcquisitionHandler,
    ProviderFileReceipt,
)
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB, InternetMusicService
from autplay.application.job_worker import JobHandlerRegistry, JobWorker, WorkerOutcome
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.application.resource_admission import ResourceAdmissionService
from autplay.application.vault_ingest import VaultIngestHandler
from autplay.application.vault_streaming import AuthorizedStream
from autplay.application.vault_uploads import VaultPrincipal
from autplay.domain.auth import Principal
from autplay.domain.jobs import JobKey
from autplay.domain.resource_admission import AcquisitionClaim, ActivationFence
from autplay.domain.resource_execution import (
    ExecutionKind,
    ExecutionTicket,
    ExitKind,
    ProcessExitEvidence,
    ProcessIdentity,
)
from autplay.domain.vault import (
    AudioTechnicalMetadata,
    ByteRange,
    ChromaprintEvidence,
    OpaqueStorageKey,
    Sha256Digest,
)
from sqlalchemy import func, select

from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]
SECONDS = 12
RATE = 8000
DURATION = SECONDS * 1000


def uid(kind: str, index: int) -> UUID:
    return uuid5(NAMESPACE_URL, f"autplay:qa:discography:{kind}:{index}")


def tone(index: int) -> bytes:
    frequency = 190 + index
    second = b"".join(
        struct.pack("<h", round(600 * math.sin(2 * math.pi * frequency * n / RATE)))
        for n in range(RATE)
    )
    out = io.BytesIO()
    with wave.open(out, "wb") as stream:
        stream.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
        stream.writeframes(second * SECONDS)
    return out.getvalue()


class WavTools:
    """Parse and read the complete PCM. The digest is test evidence, not a Chromaprint result."""

    def inspect(self, path: Path) -> AudioTechnicalMetadata:
        with wave.open(str(path), "rb") as stream:
            assert stream.getparams()[:4] == (1, 2, RATE, SECONDS * RATE)
            assert len(stream.readframes(SECONDS * RATE)) == SECONDS * RATE * 2
        return AudioTechnicalMetadata("pcm_s16le", "wav", RATE, 1, DURATION, RATE * 16, 16)

    def fingerprint(self, path: Path) -> ChromaprintEvidence:
        return ChromaprintEvidence(
            "qa-sha256", "1", DURATION, hashlib.sha256(path.read_bytes()).digest()
        )


class ReleaseInput(TypedDict):
    album: str
    tracks: list[str]


class CatalogueInput(TypedDict):
    artist: str
    releases: list[ReleaseInput]


def fixture() -> CatalogueInput:
    source = os.environ.get("AUTPLAY_QA_CATALOG_FIXTURE")
    if not source:
        return {
            "artist": "Amber Ridge",
            "releases": [
                {"album": "North", "tracks": ["First Snow", "Cold Water"]},
                {"album": "South", "tracks": ["Cold Water", "Evening Light"]},
            ],
        }
    data: CatalogueInput = json.loads(Path(source).read_text(encoding="utf-8-sig"))
    assert isinstance(data["artist"], str) and data["artist"].strip()
    assert data["releases"] and all(r["album"] and r["tracks"] for r in data["releases"])
    return data


class Catalogue:
    """Offline artist, release, recording and provider fixtures."""

    page_cache = None

    def __init__(self, data: CatalogueInput, actor: Principal) -> None:
        self.actor = actor
        self.artist = data["artist"].strip()
        self.releases = data["releases"]
        self.artist_id = uid("artist", 1)
        self.release_ids = [uid("release", i) for i in range(len(self.releases))]
        self.titles = list(dict.fromkeys(t.strip() for r in self.releases for t in r["tracks"]))
        self.ids = [uid("recording", i) for i in range(len(self.titles))]
        self.candidates = [f"qa{i:09d}" for i in range(len(self.titles))]
        self.audio = [tone(i) for i in range(len(self.titles))]
        self.queries = [" ".join(f"{self.artist} {title}"[:200].split()) for title in self.titles]
        assert len(set(self.queries)) == len(self.ids)
        assert len(set(self.audio)) == len(self.ids)

    def http(self, actor: Principal) -> nullcontext[Catalogue]:
        assert actor == self.actor
        return nullcontext(self)

    def json(self, url: str) -> dict[str, Any]:
        assert str(self.ids[0]) in url
        return {
            "id": str(self.ids[0]),
            "title": self.titles[0],
            "length": DURATION,
            "artist-credit": [{"name": self.artist}],
            "first-release-date": "2021",
        }

    @staticmethod
    def page(rows: list[dict[str, object]], offset: int, limit: int) -> dict[str, object]:
        # Force the normal pagination path even with only a few singles.
        end = offset + min(limit, 3)
        return {
            "items": rows[offset:end],
            "next_offset": end if end < len(rows) else None,
            "truncated": False,
        }

    def card(self, i: int) -> dict[str, object]:
        return {
            "recording_id": str(self.ids[i]),
            "artist": self.artist,
            "title": self.titles[i],
            "duration_ms": DURATION,
            "download_search_query": self.queries[i],
            "artist_members": [{"mbid": str(self.artist_id)}],
        }

    def artist_tracks(
        self, actor: Principal, identity: UUID, *, limit: int, offset: int
    ) -> dict[str, object]:
        assert actor == self.actor and identity == self.artist_id
        # The last recording is discoverable only by traversing the artist's editions.
        return self.page([self.card(i) for i in range(len(self.ids) - 1)], offset, limit)

    def artist_releases(
        self, actor: Principal, identity: UUID, *, limit: int, offset: int
    ) -> dict[str, object]:
        assert actor == self.actor and identity == self.artist_id
        return self.page(
            [{"entity_id": str(key), "release_date": "2021"} for key in self.release_ids],
            offset,
            limit,
        )

    def release_tracks(
        self, actor: Principal, identity: UUID, *, limit: int, offset: int
    ) -> dict[str, object]:
        assert actor == self.actor
        release = self.releases[self.release_ids.index(identity)]
        rows = [
            dict(
                self.card(self.titles.index(title.strip())),
                entity_id=str(uid(str(identity), n)),
                release_id=str(identity),
                disc_number=1,
                track_number=n,
            )
            for n, title in enumerate(release["tracks"], 1)
        ]
        return {**self.page(rows, offset, limit), "edition_title": release["album"]}

    def search(self, query: str) -> list[dict[str, object]]:
        i = self.queries.index(query)
        return [
            {
                "candidate_id": self.candidates[i],
                "provider": "YouTube",
                "title": self.titles[i],
                "artist": self.artist,
                "duration_ms": DURATION,
                "rank": 1,
            }
        ]

    search_released_performance = search


class SyntheticProvider:
    """Use the provider staging fixture's process test double inside the real acquisition worker."""

    def __init__(
        self,
        catalogue: Catalogue,
        storage: FilesystemVaultStorage,
        service: ResourceAdmissionService,
    ) -> None:
        self.catalogue, self.storage, self.service = catalogue, storage, service
        self.transfers: list[int] = []

    def execute(
        self,
        claim: AcquisitionClaim,
        fence: ActivationFence,
        candidate_id: str,
        *,
        released_performance: bool = False,
    ) -> ProviderFileReceipt:
        i = self.catalogue.candidates.index(candidate_id)
        self.transfers.append(i)
        payload = self.catalogue.audio[i]
        digest = hashlib.sha256(payload).digest()
        permit = self.service.open_io(claim, fence, claim.acquisition_id)
        ticket = ExecutionTicket(
            uuid4(), uuid4(), permit, ExecutionKind.PROVIDER, claim.acquisition_id
        )
        self.service.prepare_execution(claim, ticket)
        child = ProcessIdentity(34567 + i, b"c" * 32)
        self.service.start_execution(claim, ticket, child)
        key = OpaqueStorageKey(f"provider-{ticket.execution_id.hex}")
        self.storage.create_staging(key)
        self.storage.write_chunk(
            key, offset=0, payload=payload, payload_sha256=Sha256Digest(digest)
        )
        verified = self.storage.verify_staging(key)
        assert verified.sha256.value == digest and verified.byte_size == len(payload)
        proof = ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"e" * 32, 0, child)
        self.service.confirm_execution_exit(ticket, proof)
        self.service.close_io(permit)
        return ProviderFileReceipt(ticket.execution_id, verified)


def readback(storage: FilesystemVaultStorage, stream: AuthorizedStream, payload: bytes) -> None:
    digest = hashlib.sha256(payload).digest()
    assert stream.sha256.value == digest and stream.byte_size == len(payload)
    assert storage.verify_object(stream.storage_key).sha256 == stream.sha256
    parts = []
    middle = len(payload) // 2
    for start, end in [(0, middle - 1), (middle, len(payload) - 1)]:
        reader = storage.open_range(
            stream.storage_key,
            ByteRange(start, end),
            expected_size=stream.byte_size,
            verified_at=stream.verified_at,
        )
        parts.append(b"".join(reader))
    assert b"".join(parts) == payload


type ObjectSnapshot = tuple[UUID, UUID, UUID, UUID, str, datetime, int, int]


def inventory(
    harness: AdmissionHarness,
    catalogue: Catalogue,
    storage: FilesystemVaultStorage,
    root: Path,
    expected: set[int],
) -> tuple[dict[int, ObjectSnapshot], int]:
    state: dict[int, ObjectSnapshot] = {}
    inv = storage.inventory()
    assert not inv.staging_keys and not inv.quarantine_keys
    assert len(inv.object_keys) == len(expected)
    with harness.sessions() as session:
        for table in (
            VaultObjectRow,
            VaultReplicaRow,
            AudioVariantRow,
            LibraryEntryRow,
            UploadSessionRow,
            InternetAcquisitionRow,
        ):
            assert session.scalar(select(func.count()).select_from(table)) == len(expected)
        runtime = PostgresVaultRuntime(session)
        contexts = PostgresCatalogueContextRepository(session)
        owner = catalogue.actor
        for source in session.scalars(select(InternetAcquisitionRow)):
            i = catalogue.candidates.index(source.candidate_id)
            assert source.user_id == owner.user_id and source.state == "READY"
            receipt = contexts.for_acquisition(owner.user_id, source.acquisition_id)
            assert receipt is not None and receipt.card.recording_mbid == catalogue.ids[i]
            assert source.upload_id is not None
            upload = session.get_one(UploadSessionRow, source.upload_id)
            assert (
                upload.state == "COMMITTED" and upload.audio_variant_id == source.audio_variant_id
            )
            ref = source.user_track_ref_id
            assert ref is not None
            entry = session.scalars(
                select(LibraryEntryRow).where(LibraryEntryRow.user_track_ref_id == ref)
            ).one()
            assert entry.user_id == owner.user_id and entry.availability_status == "VAULT"
            variant = runtime.resolve_owner_playback_variant(owner.user_id, ref)
            assert variant == source.audio_variant_id
            stream = runtime.resolve_stream(VaultPrincipal(owner.user_id, owner.device_id), variant)
            readback(storage, stream, catalogue.audio[i])
            key = stream.storage_key.value
            stat = (root / "objects" / key[:2] / key[2:4] / key).stat()
            state[i] = (
                ref,
                variant,
                source.upload_id,
                source.acquisition_id,
                key,
                stream.verified_at,
                stat.st_ino,
                stat.st_mtime_ns,
            )
        assert set(state) == expected
        changes = session.scalar(select(func.count()).select_from(SyncEventRow))
        assert changes is not None
    return state, changes


@pytest.mark.parametrize("scenario", ["recording", "release", "artist", "chain"])
def test_foksin_vault(admission: AdmissionHarness, tmp_path: Path, scenario: str) -> None:
    admission.budget(transfers=1)
    actor = admission.actor()
    other = admission.actor()
    catalogue = Catalogue(fixture(), actor)
    root = tmp_path / "vault"
    storage = FilesystemVaultStorage(root)
    provider = SyntheticProvider(catalogue, storage, admission.service)
    downloads = CatalogDownloads(
        admission.sessions,
        cast(MusicDiscoveryService, catalogue),
        CatalogueContextService(admission.sessions, catalogue.http),
        InternetMusicService(admission.sessions, storage, cast(InternetMusicProvider, catalogue)),
    )
    worker = JobWorker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(admission.sessions),
        worker_id="qa-catalogue",
        registry=JobHandlerRegistry(
            {
                INTERNET_ACQUIRE_JOB: ControlledInternetAcquisitionHandler(
                    PostgresInternetAcquisitionRepository(admission.sessions),
                    admission.service,
                    provider,
                ),
                JobKey("vault.ingest", 1): VaultIngestHandler(
                    repository=TransactionalIngestRepository(
                        SqlAlchemyVaultUnitOfWorkFactory(admission.sessions)
                    ),
                    storage=storage,
                    media=WavTools(),
                    fingerprints=WavTools(),
                ),
            }
        ),
    )
    waited = 0
    release = {catalogue.titles.index(t.strip()) for t in catalogue.releases[0]["tracks"]}
    all_tracks = set(range(len(catalogue.ids)))
    scopes = {
        "recording": (catalogue.ids[0], {0}),
        "release": (catalogue.release_ids[0], release),
        "artist": (catalogue.artist_id, all_tracks),
    }
    seen: set[int] = set()
    stable: dict[int, ObjectSnapshot] = {}
    previous_changes: int | None = None
    steps: list[dict[str, str | int | bool]] = []
    for kind in ["recording", "release", "artist"] if scenario == "chain" else [scenario]:
        target, expected = scopes[kind]
        for repeat in (False, True):
            operation = uuid4()
            previous = len(provider.transfers)
            view = downloads.preview(actor, operation, kind, target, False)
            for _ in range(100 + 12 * (len(all_tracks) + len(catalogue.releases))):
                if view["phase"] == "complete":
                    break
                if view.get("retry_after_seconds"):
                    assert view["wait_reason"] in {
                        "music_catalogue_busy",
                        "music_search_rate_limit",
                    }
                    delay = view["retry_after_seconds"] + 1
                    waited += delay
                    assert waited <= 75
                    time.sleep(delay)
                if view["phase"] == "preview":
                    assert view["total"] == len(expected) and not view["issues"]
                    assert view["counts"]["vault"] == len(expected & seen)
                    assert view["counts"]["available"] == len(expected - seen)
                    view = downloads.command(actor, operation, "start")
                    assert downloads.command(actor, operation, "start") == view
                    continue
                view = downloads.command(actor, operation, "advance")
                if view["phase"] == "downloading" and view["counts"]["queued"]:
                    for _ in range(3):
                        tick = worker.run_once()
                        if tick.outcome == WorkerOutcome.IDLE:
                            break
                        assert tick.outcome == WorkerOutcome.COMPLETED, tick
            assert view["phase"] == "complete" and not view["issues"]
            assert view["total"] == view["counts"]["vault"] == len(expected)
            assert downloads.preview(actor, operation, kind, target, False) == view
            for action in ("start", "advance", "status"):
                assert downloads.command(actor, operation, action) == view
            with pytest.raises(MusicError, match="catalog_download_missing"):
                downloads.device_files(other, operation, 0)
            assert sorted(provider.transfers[previous:]) == sorted(expected - seen)
            seen.update(expected)
            assert sorted(provider.transfers) == sorted(seen)
            with admission.sessions() as session:
                state = session.get_one(CatalogDownloadRow, operation).document
                assert set(state["recordings"]) == {str(catalogue.ids[i]) for i in expected}
                if kind != "recording":
                    for item in state["recordings"].values():
                        assert item["edition"]["release_mbid"] in {
                            str(x) for x in catalogue.release_ids
                        }
            files: list[dict[str, Any]] = []
            offset: int | None = 0
            while offset is not None:
                page = downloads.device_files(actor, operation, offset)
                assert not page["unavailable"]
                files.extend(page["files"])
                offset = page["next_offset"]
            current, changes = inventory(admission, catalogue, storage, root, seen)
            assert all(current[i] == stable[i] for i in stable)
            assert len(files) == len(expected)
            assert {f["audio_variant_id"] for f in files} == {str(current[i][1]) for i in expected}
            if repeat:
                assert current == stable and changes == previous_changes
            stable, previous_changes = current, changes
            steps.append(
                {
                    "scope": kind,
                    "repeat": repeat,
                    "selected": len(expected),
                    "written": len(provider.transfers) - previous,
                    "objects": len(seen),
                    "readbackBytes": sum(len(catalogue.audio[i]) for i in expected),
                }
            )
    assert worker.run_once().outcome == WorkerOutcome.IDLE
    print(
        json.dumps(
            {
                "scenario": scenario,
                "steps": steps,
                "waitSeconds": waited,
            }
        )
    )
