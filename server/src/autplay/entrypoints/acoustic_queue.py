"""Private, single-consumer verification worker for the 1.1.8 acquisition queue."""

import argparse
import hashlib
import json
import math
import os
import re
import shutil
import signal
import tempfile
import threading
import time
from collections.abc import Sequence
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict
from pathlib import Path
from typing import Any
from uuid import UUID

from sqlalchemy import Engine, create_engine
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from autplay.adapters.media.recording_audit import (
    MAX_SECONDS,
    Edition,
    acoustid_fingerprint,
    candidate_editions,
    inspect_audience,
    inspect_signal,
    recording_metadata,
    valid_isrc,
)
from autplay.adapters.postgresql.recording_reference import lookup_reference
from autplay.adapters.public_track_metadata import MusicBrainzMetadataProvider
from autplay.domain.music_variations import cover_evidence, variation_kind
from autplay.domain.recording_evidence import (
    Document,
    assess,
    check_version,
    duration_evidence,
    reference_bitrate,
    screen,
)
from autplay.domain.vault import MediaValidationError
from autplay.ports.track_metadata import MetadataProviderError
from autplay.runtime.settings import audit_acoustid_keys, load_worker_settings


def _write(path: Path, value: Document) -> None:
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        tmp.write(json.dumps(value, ensure_ascii=False, allow_nan=False).encode())
        tmp.flush()
        os.fsync(tmp.fileno())
    Path(tmp.name).replace(path)


def _read(path: Path, limit: int = 4_000_000) -> Document:
    if path.is_symlink() or not path.is_file() or path.stat().st_size > limit:
        raise ValueError
    value = json.loads(path.read_bytes())
    if not isinstance(value, dict):
        raise ValueError
    return value


class Worker:
    """Screen the recording before publication. Verify work and signal in the background."""

    def __init__(
        self, state: Path, editions: list[Edition], *, vault: Engine | None = None
    ) -> None:
        self.state = state
        self.vault = vault
        self.editions = editions
        self.keys = audit_acoustid_keys()
        self.api = MusicBrainzMetadataProvider()
        self.catalog = MusicBrainzMetadataProvider()
        self.next_lookup = 0.0
        self.next_catalog = 0.0
        self.catalog_lock = threading.Lock()
        for name in ("mb-recording", "mb-work", "pending", "reviews", "attempts"):
            (state / name).mkdir(mode=0o700, parents=True, exist_ok=True)

    def close(self) -> None:
        self.api.http.client.close()
        self.catalog.http.client.close()

    def lookup(self, kind: str, identifier: str) -> Document:
        identity = str(UUID(identifier))
        include = {
            "recording": "artist-credits+work-rels+isrcs+releases+release-groups",
            "work": "recording-rels",
        }[kind]
        path = self.state / ("mb-" + kind) / (identity + ".json")
        if path.is_file() and time.time() - path.stat().st_mtime < 30 * 86400:
            return _read(path)
        # Both stages share the same MusicBrainz budget. Never keep a queue
        # candidate waiting through a long Retry-After or an unrelated slow lookup.
        if not self.catalog_lock.acquire(timeout=1.5):
            raise MetadataProviderError("metadata_provider_busy", retryable=True)
        try:
            if path.is_file() and time.time() - path.stat().st_mtime < 30 * 86400:
                return _read(path)
            return self._fetch_catalog(kind, identity, include, path)
        finally:
            self.catalog_lock.release()

    def _fetch_catalog(self, kind: str, identity: str, include: str, path: Path) -> Document:
        delay = self.next_catalog - time.monotonic()
        if delay > 1.5:
            raise MetadataProviderError("metadata_provider_busy", retryable=True)
        time.sleep(max(0, delay))
        self.next_catalog = time.monotonic() + 1.2
        try:
            doc = self.catalog.http.json(
                f"https://musicbrainz.org/ws/2/{kind}/{identity}?inc={include}&fmt=json"
            )
        except MetadataProviderError as exc:
            self.next_catalog = time.monotonic() + min(300, exc.retry_after_seconds or 2)
            raise
        if doc.get("id") == identity:
            _write(path, doc)
        return doc

    def _reuse(self, job: Document, size: int) -> bool:
        if (
            self.vault is None
            or cover_evidence(job["tags"])
            or not reference_bitrate(job.get("bitrate_bps"))
        ):
            return False
        try:
            with Session(self.vault) as session:
                proof = lookup_reference(
                    session, job["sha256"], size, job["artist"], job["title"], job["seconds"]
                )
        except SQLAlchemyError:
            job["vault_unavailable"] = True
            return False
        if not proof:
            return False
        editions = candidate_editions(self.editions, job["artist"], job["title"], job["seconds"])
        if not any(valid_isrc(e.isrc) == proof["isrc"] for e in editions):
            return False
        if any(
            valid_isrc(job["tags"][k]) != proof["isrc"]
            for k in ("isrc", "tsrc")
            if job["tags"].get(k)
        ):
            return False
        job.update(fingerprint=proof.pop("fingerprint"), vault_proof=proof, matches=[])
        return True

    def identify(self, job: Document, audio: Path) -> None:
        job["tags"], job["bitrate_bps"] = recording_metadata(audio)
        if self._reuse(job, audio.stat().st_size):
            return
        job["fingerprint"] = acoustid_fingerprint(audio)
        client, user = self.keys
        if self.next_lookup - time.monotonic() > 2:
            job.update(matches=[], unavailable=True)
            return
        time.sleep(max(0, self.next_lookup - time.monotonic()))
        self.next_lookup = time.monotonic() + 0.37
        try:
            job["acoustid_requested"] = True
            job["matches"] = self.api.acoustid_matches(
                job["fingerprint"],
                int(job["seconds"]),
                client.get_secret_value(),
                user_key=user.get_secret_value(),
            )
        except MetadataProviderError as exc:
            self.next_lookup = time.monotonic() + min(300, exc.retry_after_seconds or 2)
            job.update(matches=[], unavailable=True)

    def _screen(self, job: Document, audio: Path | None = None) -> str:
        decision = screen(job)
        if decision == "review" and "vault_proof" in job:
            decision = "matched"
        if decision not in ("matched", "review"):
            return decision
        tags = job["tags"]
        if (
            variation_kind(None, False, None, None, job["title"]) != "LIVE"
            and variation_kind(None, False, None, tags.get("version"), tags.get("title")) == "LIVE"
        ):
            job["version_check"] = "live_tag"
            return "wrong_version"
        editions = candidate_editions(self.editions, job["artist"], job["title"], job["seconds"])
        codes = {code for e in editions if (code := valid_isrc(e.isrc))}
        try:
            version = check_version(job, codes, self.lookup)
        except MetadataProviderError, OSError, ValueError, TypeError, KeyError, AttributeError:
            version = "unavailable"
        job["version_check"] = version
        # Only use the acoustic heuristic as a veto for unidentified versions.
        # Positive matches, Vault proofs and explicit live requests take precedence.
        if (
            decision == "review"
            and version in ("unconfirmed", "unavailable", "ambiguous")
            and audio is not None
            and 24 <= job["seconds"] < MAX_SECONDS
        ):
            try:
                start, end = inspect_audience(audio)
            except MediaValidationError, OSError:
                job["audience_check_unavailable"] = True
            else:
                job["audience_windows"] = [start, end]
                if min(start, end) >= 2 and start + end >= 6:
                    job["version_check"] = "suspected_live"
                    return "wrong_version"
        # The acquisition gate already treats wrong_version as a candidate miss
        # and moves to the next eligible result, including on SoundCloud.
        return "wrong_version" if version == "live" else decision

    def enrich(self, folder: Path) -> None:
        record = _read(folder / "job.json")
        digest = record["sha256"]
        result: Document = {"status": "review", "reference": False}
        try:
            audio = folder / "audio"
            with audio.open("rb") as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                    raise ValueError
            review = inspect_signal(audio)
            record["signal"] = asdict(review)
            editions = candidate_editions(
                self.editions, record["artist"], record["title"], record["seconds"]
            )
            codes = {code for e in editions if (code := valid_isrc(e.isrc))}
            if proof := record.get("vault_proof"):
                # The original evidence is retained separately from fresh API responses.
                # Never turn a title, an artist or a prefix-only match into a new reference.
                if (
                    proof["isrc"] not in codes
                    or cover_evidence(record)
                    or cover_evidence(record["tags"])
                ):
                    raise ValueError
                result = {k: proof[k] for k in ("work", "release", "acoustid", "mbid", "score")}
                result.update(
                    status="strong",
                    artist_title=True,
                    official=True,
                    unique=True,
                    conflicting=False,
                    isrcs=[proof["isrc"]],
                    cover=None,
                )
            else:
                result = assess(record, codes, self.lookup)
            tags = record["tags"]
            isrc_ok = all(
                valid_isrc(tags[k]) in result["isrcs"] for k in ("isrc", "tsrc") if tags.get(k)
            )
            result["reference"] = bool(
                result["unique"]
                and "duration_evidence" not in record
                and reference_bitrate(record.get("bitrate_bps"))
                and record.get("version_check") == "checked"
                and not review.reasons
                and isrc_ok
                and abs(review.seconds - record["seconds"]) <= 2
            )
        except (
            ValueError,
            TypeError,
            KeyError,
            AttributeError,
            OSError,
            MediaValidationError,
            MetadataProviderError,
        ):
            result.update(status="review", reference=False, incomplete=True)
        record.update(result, finished=time.time())
        _write(self.state / "reviews" / (digest + ".json"), record)
        shutil.rmtree(folder)

    def process(self, folder: Path, pool: ThreadPoolExecutor) -> None:
        started = time.monotonic()
        token = folder.name
        target = self.state / "pending" / token
        job = _read(folder / "claimed.json", 65536)
        audio = folder / "audio"
        if (
            audio.is_symlink()
            or not audio.is_file()
            or not 1 <= audio.stat().st_size <= 128 * 1024 * 1024
            or not all(
                isinstance(job[k], str) and 0 < len(job[k]) <= 2048 for k in ("artist", "title")
            )
            or job["provider"] not in ("hitmo", "soundcloud")
            or type(job["seconds"]) not in (int, float)
            or not math.isfinite(job["seconds"])
            or not 1 <= job["seconds"] <= 86400
        ):
            raise ValueError
        expected = job.get("duration_reference")
        job = {k: job[k] for k in ("artist", "title", "provider", "seconds", "sha256")}
        target.mkdir(mode=0o700)
        try:
            private = target / "audio"
            # A hard link still belongs to the provider. Keep a server-owned
            # snapshot for the background job and verify it during transfer.
            sha = hashlib.sha256()
            size = 0
            with audio.open("rb") as source, private.open("xb") as dest:
                job["linked"] = os.fstat(source.fileno()).st_nlink > 1
                while block := source.read(1024 * 1024):
                    size += len(block)
                    if size > 128 * 1024 * 1024:
                        raise ValueError
                    sha.update(block)
                    dest.write(block)
            digest = sha.hexdigest()
            if not size or job["sha256"] != digest:
                raise ValueError
            job.update(audio_bytes=size, transfer_seconds=time.monotonic() - started)
            self.identify(job, private)
            decision = self._screen(job, private)
            proof = None
            if expected is not None and decision in ("matched", "review"):
                if (
                    decision == "matched"
                    and type(expected) in (float, int)
                    and math.isfinite(expected)
                ):
                    try:
                        proof = duration_evidence(job, expected, self.lookup)
                    except (
                        MetadataProviderError,
                        OSError,
                        ValueError,
                        TypeError,
                        KeyError,
                        AttributeError,
                    ):
                        job["duration_lookup_unavailable"] = True
                if proof is not None:
                    job["duration_evidence"] = proof
                else:
                    decision = "duration_mismatch"
            job.update(decision=decision, elapsed=time.monotonic() - started, checked=time.time())
            _write(self.state / "attempts" / (token + ".json"), job)
            if decision in ("review", "matched"):
                _write(target / "job.json", job)
                pool.submit(self.enrich, target)
        finally:
            if not (target / "job.json").exists():
                shutil.rmtree(target, ignore_errors=True)
        response: Document = dict(sha256=digest, decision=decision)
        if proof is not None:
            response["duration_evidence"] = proof
        _write(folder / "decision.json", response)


def run(exchange: Path, worker: Worker, stop: threading.Event) -> None:
    with ThreadPoolExecutor(max_workers=1) as pool:
        for folder in (worker.state / "pending").glob("candidate-*"):
            if (folder / "job.json").is_file():
                pool.submit(worker.enrich, folder)
        while not stop.wait(0.025):
            for folder in exchange.glob("candidate-*"):
                if (
                    not re.fullmatch(r"candidate-[a-z0-9_]{8,40}", folder.name)
                    or folder.is_symlink()
                    or not (folder / "request.json").is_file()
                    or (folder / "decision.json").exists()
                ):
                    continue
                # Claim exactly once. The client can unlink the decision before
                # removing its request when cleaning the temporary directory.
                try:
                    (folder / "request.json").rename(folder / "claimed.json")
                except OSError:
                    continue
                try:
                    worker.process(folder, pool)
                except OSError, ValueError, TypeError, KeyError, MediaValidationError:
                    if folder.is_dir() and not folder.is_symlink():
                        _write(folder / "decision.json", {"decision": "error"})


def main(argv: Sequence[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--exchange", type=Path, required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--catalog", type=Path, required=True)
    parser.add_argument(
        "--reuse-vault",
        action="store_true",
        help="Look up exact verified Vault objects before AcoustID",
    )
    args = parser.parse_args(argv)
    exchange = args.exchange.resolve()
    state = args.state.resolve()
    if state.is_relative_to(exchange) or exchange.is_relative_to(state):
        parser.error("Use separate private directories for exchange and verifier state")
    exchange.mkdir(parents=True, mode=0o700, exist_ok=True)
    editions = [Edition(**entry) for entry in json.loads(args.catalog.read_bytes())]
    stop = threading.Event()

    def halt(*_: Any) -> None:
        stop.set()

    signal.signal(signal.SIGTERM, halt)
    signal.signal(signal.SIGINT, halt)
    engine = None
    if args.reuse_vault:
        engine = create_engine(
            load_worker_settings().database_url.get_secret_value(),
            pool_pre_ping=True,
            connect_args={"connect_timeout": 3, "options": "-c statement_timeout=3000"},
        )
    worker = Worker(state, editions, vault=engine)
    try:
        run(exchange, worker, stop)
    finally:
        worker.close()
        if engine is not None:
            engine.dispose()


if __name__ == "__main__":
    main()
