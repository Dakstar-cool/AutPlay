"""Resumable file-only queue. AutPlay database and Vault authority are deliberately separate."""

from __future__ import annotations

import hashlib
import math
import shutil
import tempfile
import threading
import time
from collections.abc import Mapping
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from contextlib import closing
from dataclasses import asdict
from pathlib import Path
from typing import Any

from .acoustic_gate import HitmoCheck, current_check, valid_duration_evidence
from .acquisition_policy import (
    MAX_TRACK_SECONDS,
    album_edit_conflict,
    track_duration_allowed,
    track_review_reasons,
)
from .download_index import DownloadIndex
from .matching import candidate_matches, hitmo_match_rank, reference_spelling
from .models import AcquiredArtifact, PlaylistItem, ProviderFailure, ProviderMiss
from .normalization import normalize_items
from .orchestrator import DownloadSession, PlaylistDownloadError
from .playlist import (
    CATALOGUE_HEADER,
    MAX_IMPORT_BYTES,
    SHARED_HEADER,
    normalize_numbered_collection,
    parse_playlist,
)
from .provider_cache import CachedProvider, ProviderMissCache
from .providers.base import AcquisitionProvider
from .publication import configured_owner, stored_receipt
from .publication import track_key as _key
from .queue_store import (
    audio_receipt,
    exclusive_lock,
    inspect_receipt,
    make_directory,
    read_json,
    sync_directory,
    verify_receipt,
    write_json,
)
from .source_metadata import bounded_source_metadata


def _directory(path: Path) -> Path:
    absolute = path.absolute()
    if any(part.is_symlink() or part.is_junction() for part in (absolute, *absolute.parents)):
        raise PlaylistDownloadError("queue_link_directory_rejected")
    make_directory(absolute)
    return absolute.resolve()


def enqueue(
    input_file: Path,
    root: Path,
    output: Path,
    *,
    normalize: bool = False,
    normalization_catalog: Path | None = None,
    auto_durations: bool = False,
    stop: threading.Event | None = None,
) -> dict[str, Any]:
    with input_file.open("rb") as handle:
        payload = handle.read(MAX_IMPORT_BYTES + 1)
    if normalize and not payload.startswith(
        ((CATALOGUE_HEADER + "\n").encode(), (SHARED_HEADER + "\n").encode())
    ):
        payload, _stats = normalize_numbered_collection(payload)
    parsed = parse_playlist(payload)
    changes: list[dict[str, Any]]
    if parsed.rows[0].pass_id is not None:
        rows, changes = parsed.rows, []
    else:
        rows, changes = normalize_items(parsed.rows, catalog_path=normalization_catalog)
    jobs = {_key(item): asdict(item) for item in rows if item.error_code is None}
    for item_data in jobs.values():
        if item_data.get("expected_duration_seconds") is None:
            item_data.pop("expected_duration_seconds", None)
        if item_data.get("catalogue_id") is None:
            item_data.pop("catalogue_id", None)
        if item_data.get("request_id") is None:
            item_data.pop("request_id", None)
    if not jobs:
        raise PlaylistDownloadError("queue_has_no_valid_tracks")
    root, output = _directory(root), _directory(output)
    document = {
        "schema_version": 1,
        "playlist_sha256": hashlib.sha256(payload).hexdigest(),
        "output": str(output),
        "requested": len(parsed.rows),
        "malformed": sum(item.error_code is not None for item in rows),
        "duplicates": sum(item.error_code is None for item in rows) - len(jobs),
        "jobs": jobs,
    }
    with exclusive_lock(root / "queue.lock"):
        manifest = root / "queue.json"
        saved = read_json(manifest, max_bytes=32 * 1024 * 1024) if manifest.exists() else None
        if (saved and saved.get("auto_durations")) or (
            auto_durations
            and saved is None
            and any("expected_duration_seconds" not in j for j in jobs.values())
        ):
            from .duration_lookup import enrich

            if saved and (
                saved.get("playlist_sha256") != document["playlist_sha256"]
                or not isinstance(saved.get("jobs"), dict)
                or saved["jobs"].keys() != jobs.keys()
            ):
                raise PlaylistDownloadError("queue_input_changed_use_new_queue_directory")
            enrich(root, jobs, resume=saved is not None, stop=stop)
            document["auto_durations"] = True
        if saved is not None:
            if saved != document:
                raise PlaylistDownloadError("queue_input_changed_use_new_queue_directory")
        else:
            write_json(manifest, document)
        write_json(root / "normalization.json", {"version": 1, "changes": changes})
    return queue_status(root)


def _load(root: Path) -> dict[str, Any]:
    document = read_json(root / "queue.json", max_bytes=32 * 1024 * 1024)
    if document.get("schema_version") != 1 or not isinstance(document.get("jobs"), dict):
        raise PlaylistDownloadError("queue_manifest_invalid")
    if not 1 <= len(document["jobs"]) <= 10_000:
        raise PlaylistDownloadError("queue_manifest_invalid")
    try:
        for key, item in document["jobs"].items():
            if _key(PlaylistItem(**item)) != key:
                raise ValueError
        if not Path(document["output"]).is_absolute():
            raise ValueError
    except (TypeError, ValueError, KeyError) as error:
        raise PlaylistDownloadError("queue_manifest_invalid") from error
    return document


def _state(root: Path, key: str) -> dict[str, Any]:
    path = root / "jobs" / f"{key}.json"
    if not path.exists():
        return {"state": "pending", "attempts": 0}
    state = read_json(path)
    if state.get("state") not in {
        "pending",
        "running",
        "retry",
        "downloaded",
        "not_found",
        "failed",
        "needs_review",
    } or not isinstance(state.get("attempts"), int):
        raise PlaylistDownloadError("queue_job_state_invalid")
    return state


def queue_status(root: Path) -> dict[str, Any]:
    document = _load(root)
    counts = dict.fromkeys(
        ("pending", "running", "retry", "downloaded", "not_found", "failed", "needs_review"), 0
    )
    next_retry: float | None = None
    for key in document["jobs"]:
        state = _state(root, key)
        counts[state["state"]] += 1
        if state["state"] == "retry":
            next_retry = min(next_retry or float("inf"), float(state["next_retry"]))
    complete = not (counts["pending"] or counts["running"] or counts["retry"])
    return {
        "state": "finished" if complete else "pending",
        "requested": document["requested"],
        "unique_tracks": len(document["jobs"]),
        "duplicates": document["duplicates"],
        "malformed": document["malformed"],
        **counts,
        "next_retry_unix": None if (root / "cancelled").exists() else next_retry,
        "cancel_requested": (root / "cancelled").exists(),
        "paused": (root / "pause").exists(),
        "imported_to_autplay": False,
    }


def _source_matches(
    item: PlaylistItem, fields: dict[str, Any], duration: object, *, provider: object = None
) -> bool:
    artist, title = fields.get("artist"), fields.get("title")
    if provider == "hitmo":
        if not isinstance(artist, str) or not isinstance(title, str):
            return False
        identity_ok = hitmo_match_rank(item.artist, item.title, artist, title) > 0 or (
            reference_spelling(item.artist, item.title, artist, title)
        )
    else:
        identity_ok = candidate_matches(
            {"track": title, "artist": artist}, artist=item.artist, title=item.title
        )
    return (
        (
            item.catalogue_id is None
            or fields.get("mb_recording_id", item.catalogue_id) == item.catalogue_id
        )
        and not album_edit_conflict(fields.get("album"), item.title, item.album)
        and identity_ok
        and item.expected_duration_seconds is not None
        and isinstance(duration, (int, float))
        and not isinstance(duration, bool)
        and math.isfinite(duration)
        and duration > 0
        and abs(duration - item.expected_duration_seconds) <= 2
    )


def catalogue_pass_receipts(root: Path, *, output: Path | None = None) -> dict[str, dict[str, Any]]:
    document = _load(root)
    output = output if output is not None else Path(document["output"])
    result: dict[str, dict[str, Any]] = {}
    for key, raw in document["jobs"].items():
        item = PlaylistItem(**raw)
        if item.pass_id is None:
            continue
        state = _state(root, key)
        if state["state"] == "needs_review":
            result[item.pass_id] = {"needs_review": True}
            continue
        if state["state"] != "downloaded":
            continue
        directory = output / "tracks" / key
        try:
            stored = stored_receipt(directory, key)
            receipt = stored or inspect_receipt(directory, key)
        except (OSError, ValueError, PlaylistDownloadError):
            # A previously completed job with unavailable evidence is not a provider miss.
            result[item.pass_id] = {"needs_review": True}
            continue
        if stored:
            result[item.pass_id] = {"needs_review": True}
        evidence = receipt.get("source_metadata")
        fields = evidence.get("fields") if isinstance(evidence, dict) else None
        if not isinstance(fields, dict):
            continue
        if not all(isinstance(fields.get(name), str) for name in ("title", "artist")):
            continue
        measured = receipt.get("source_duration_seconds", receipt.get("duration_seconds"))
        if not isinstance(measured, (float, int)) or not _source_matches(
            item, fields, measured, provider=receipt.get("provider")
        ):
            continue
        result[item.pass_id] = {
            "sha256": receipt["sha256"],
            "provider": receipt["provider"],
            "title": fields["title"],
            "artist": fields["artist"],
            "duration_ms": round(measured * 1000),
        }
        if stored:
            result[item.pass_id]["stored_in_vault"] = True
    return result


class _VerifiedProvider:
    def __init__(self, provider: AcquisitionProvider, max_bytes: int) -> None:
        self.provider = provider
        self.name = provider.name
        self.requires_rights_confirmation = provider.requires_rights_confirmation
        self.requires_proxy = getattr(provider, "requires_proxy", False)
        self.max_parallelism = getattr(provider, "max_parallelism", 1)
        self.max_bytes = max_bytes

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact:
        directory = output_directory / self.name
        make_directory(directory)
        check = (
            HitmoCheck(allow_alternate=item.pass_id is None and not item.album)
            if self.name == "hitmo"
            else None
        )
        token = current_check.set(check)
        try:
            artifact = self.provider.acquire(item, directory)
        finally:
            current_check.reset(token)
        try:
            receipt = audio_receipt(
                directory,
                max_bytes=self.max_bytes,
                expected_seconds=item.expected_duration_seconds
                or artifact.expected_duration_seconds,
                **({"decoded_digest": check.decoded} if check and check.decoded else {}),
            )
            # The provider's own declared duration cannot vouch for a long recording.
            actual_seconds = float(str(receipt["duration_seconds"]))
            if actual_seconds > MAX_TRACK_SECONDS:
                reasons = track_review_reasons(
                    actual_seconds, item.title, item.album, reference=item.expected_duration_seconds
                )
                if reasons:
                    raise ProviderMiss(self.name, reasons[0])
            if check and check.evidence is not None:
                if not item.expected_duration_seconds or not valid_duration_evidence(
                    check.evidence,
                    receipt["sha256"],
                    item.expected_duration_seconds,
                    float(str(receipt["duration_seconds"])),
                ):
                    raise PlaylistDownloadError("queue_reference_duration_mismatch")
                receipt["duration_evidence"] = check.evidence
            if artifact.provider != self.name or artifact.artifact_ref != (
                f"sha256:{str(receipt['sha256'])[:12]}"
            ):
                raise PlaylistDownloadError("queue_provider_artifact_mismatch")
            evidence = bounded_source_metadata(artifact.source_metadata, provider=self.name)
            if item.pass_id is not None:
                fields = evidence.get("fields") if evidence is not None else None
                duration = receipt["duration_seconds"]
                if not isinstance(fields, dict) or not _source_matches(
                    item, fields, duration, provider=self.name
                ):
                    raise ProviderMiss(self.name, "exact_match_not_found")
            # Keep the verified bytes and duration intact, including silent boundaries.
            item_data = asdict(item)
            owner = configured_owner()
            if owner:
                # Legacy Sona readers predate request_id on ordinary playlist items.
                if item.request_id is None:
                    item_data.pop("request_id")
                receipt["vault_handoff_owner"] = owner
            receipt.update(
                {
                    "schema_version": 1,
                    "key": _key(item),
                    "provider": self.name,
                    "item": item_data,
                    "identity_version": artifact.identity_version,
                }
            )
            if evidence is not None:
                receipt["source_metadata"] = evidence
            write_json(output_directory / "receipt.json", receipt)
        except PlaylistDownloadError as error:
            raise ProviderFailure(self.name, str(error)) from error
        except (ValueError, OSError) as error:
            raise ProviderFailure(self.name, "queue_receipt_failed") from error
        return artifact


class StandaloneDownloadProvider(_VerifiedProvider):
    """Apply the same validation before publishing into the flat CLI output."""

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact:
        from .providers.hitmo import _publish_exclusive
        from .providers.jamendo import JamendoToolError, _publish_pair

        make_directory(output_directory)
        with tempfile.TemporaryDirectory(dir=output_directory, prefix=".autplay-download-") as temp:
            stage = Path(temp)
            result = super().acquire(item, stage)
            receipt = read_json(stage / "receipt.json")
            audio = stage / self.name / receipt["filename"]
            attribution = audio.with_suffix(".jamendo.json")
            if attribution.is_file():
                try:
                    _publish_pair(audio, attribution, output_directory, audio.stem)
                except JamendoToolError as error:
                    raise ProviderFailure(self.name, error.code) from error
            else:
                _publish_exclusive(audio, output_directory, audio.name)
            return result


def _publish(stage: Path, destination: Path, key: str) -> None:
    receipt = verify_receipt(stage, key)
    # Preserve unsuccessful provider artifacts for diagnosis, outside the committed music tree.
    for entry in stage.iterdir():
        if entry.name not in {"receipt.json", receipt["provider"]}:
            quarantine = stage.parent / "quarantine" / stage.name
            make_directory(quarantine)
            entry.rename(quarantine / entry.name)
            sync_directory(quarantine)
    sync_directory(stage)
    make_directory(destination.parent)
    if destination.exists():
        raise PlaylistDownloadError("queue_output_conflict")
    stage.rename(destination)
    sync_directory(destination.parent)
    sync_directory(stage.parent)


def _staging_root(root: Path, output: Path, key: str) -> Path:
    namespace = hashlib.sha256(str(root.resolve()).encode()).hexdigest()[:16]
    return output / ".acquire" / namespace / key


def _check_cached_duration(receipt: dict[str, Any], expected: float | None) -> None:
    # The same TXT identity can later acquire a reviewed reference. Old queue keys
    # must stay readable, but a different edition may not satisfy this request.
    actual_file = receipt.get("duration_seconds")
    if (
        isinstance(actual_file, (int, float))
        and actual_file > MAX_TRACK_SECONDS
        and not track_duration_allowed(actual_file, expected)
    ):
        raise PlaylistDownloadError("queue_reference_duration_mismatch")
    if expected is None or receipt.get("provider") not in {"hitmo", "soundcloud"}:
        return
    actual = receipt.get("source_duration_seconds", receipt.get("duration_seconds"))
    if (
        not isinstance(actual, (int, float))
        or isinstance(actual, bool)
        or not math.isfinite(actual)
        or (
            abs(actual - expected) > 2
            and not (
                receipt["provider"] == "hitmo"
                and valid_duration_evidence(
                    receipt.get("duration_evidence"), receipt.get("sha256"), expected, actual
                )
            )
        )
    ):
        raise PlaylistDownloadError("queue_reference_duration_mismatch")


def _reconcile(
    root: Path, output: Path, key: str, index: DownloadIndex, expected: float | None = None
) -> dict[str, Any]:
    state = _state(root, key)
    before = state.copy()
    destination = output / "tracks" / key
    try:
        published = stored_receipt(destination, key)
        if published:
            _check_cached_duration(published, expected)
            state.update(state="downloaded", error_code=None, stored_in_vault=True)
        elif destination.exists():
            _check_cached_duration(
                index.verify(key, force=state["state"] == "needs_review"), expected
            )
            state.pop("stored_in_vault", None)
            state.update(state="downloaded", error_code=None)
        else:
            prepared = sorted(_staging_root(root, output, key).glob("*/receipt.json"))
            if not prepared and state["attempts"] > 0:
                # Recover a prepared receipt written by the earlier queue format.
                prepared = sorted((output / ".acquire" / key).glob("*/receipt.json"))
            if prepared:
                _check_cached_duration(inspect_receipt(prepared[0].parent, key), expected)
                _publish(prepared[0].parent, destination, key)
                index.verify(key)
                state.update(state="downloaded", error_code=None)
            elif state["state"] == "downloaded":
                raise PlaylistDownloadError("queue_artifact_missing")
            elif state["state"] == "running":
                state.update(state="retry", next_retry=0, error_code="worker_interrupted")
    except PlaylistDownloadError as error:
        state.update(state="needs_review", error_code=str(error))
    if state != before:
        write_json(root / "jobs" / f"{key}.json", state)
    return state


def _process(
    root: Path,
    output: Path,
    item: PlaylistItem,
    session: DownloadSession,
    *,
    max_attempts: int,
    retry_seconds: int,
    max_bytes: int,
    index: DownloadIndex,
    turn: int,
) -> None:
    key = _key(item)
    state = _state(root, key)
    state_path = root / "jobs" / f"{key}.json"
    # Another output directory can finish publication while this item waits
    # behind earlier downloads. Check again before spending a provider attempt.
    try:
        published = stored_receipt(output / "tracks" / key, key)
        if published:
            _check_cached_duration(published, item.expected_duration_seconds)
            state.update(state="downloaded", error_code=None, stored_in_vault=True)
            write_json(state_path, state)
            return
    except PlaylistDownloadError as error:
        state.update(state="needs_review", error_code=str(error))
        write_json(state_path, state)
        return
    used_attempts = state["attempts"] - state.get("attempt_budget_reset", 0)
    if used_attempts >= max_attempts:
        state.update(state="failed", error_code="attempts_exhausted")
        write_json(state_path, state)
        return
    # Reserve enough space for temporary and final provider bytes before any network request.
    if shutil.disk_usage(output).free < max_bytes * 3 + 64 * 1024 * 1024:
        raise PlaylistDownloadError("queue_disk_space_low")
    next_attempt = state["attempts"] + 1
    stage = _staging_root(root, output, key) / str(next_attempt)
    now = time.time()
    if stage.exists():
        # Preserve interrupted output and advance the staging sequence without
        # spending a provider attempt.
        state.update(
            state="retry",
            attempts=next_attempt,
            attempt_budget_reset=state.get("attempt_budget_reset", 0) + 1,
            error_code="queue_attempt_directory_conflict",
            next_retry=now + retry_seconds,
            updated_unix=now,
        )
        write_json(state_path, state)
        return
    state.update(state="running", attempts=next_attempt, updated_unix=now)
    write_json(state_path, state)
    make_directory(stage)
    outcome = session.download(item, stage, turn=turn)
    state.update(error_code=outcome.error_code, provider=outcome.provider, updated_unix=time.time())
    if outcome.status == "downloaded":
        _publish(stage, output / "tracks" / key, key)
        index.verify(key)
        state.update(state="downloaded")
    elif outcome.status == "not_found":
        state.update(state="not_found")
    elif outcome.status in {"invalid_input", "needs_review"}:
        state.update(state="needs_review")
    elif outcome.deferred:
        # attempts is also the staging sequence. Credit only an explicitly deferred
        # result, never a last error string that could hide a real earlier failure.
        state.update(
            state="retry",
            attempt_budget_reset=state.get("attempt_budget_reset", 0) + 1,
            next_retry=time.time() + retry_seconds,
        )
    elif used_attempts + 1 < max_attempts:
        state.update(
            state="retry",
            next_retry=time.time() + min(3600, retry_seconds * 2**used_attempts),
        )
    else:
        state.update(state="failed")
    write_json(state_path, state)


def run_queue(
    root: Path,
    *,
    providers: tuple[AcquisitionProvider, ...],
    rights_confirmed: frozenset[str] = frozenset(),
    max_workers: int = 2,
    max_attempts: int = 3,
    retry_seconds: int = 60,
    max_bytes: int = 200 * 1024 * 1024,
    stop: threading.Event | None = None,
    index_recheck_seconds: int = 86400,
    provider_concurrency: Mapping[str, int] | None = None,
    miss_cache_ttl_seconds: int = 0,
    miss_cache_namespace: str | None = None,
    source_order: str = "ordered",
) -> dict[str, Any]:
    if not 1 <= max_workers <= 4 or not 1 <= max_attempts <= 10 or not 1 <= retry_seconds <= 3600:
        raise PlaylistDownloadError("queue_policy_invalid")
    if not 1024 <= max_bytes <= 1024 * 1024 * 1024:
        raise PlaylistDownloadError("queue_max_bytes_invalid")
    if not 0 <= miss_cache_ttl_seconds <= 86400:
        raise PlaylistDownloadError("miss_cache_ttl_invalid")
    cache = (
        ProviderMissCache(
            root / "provider-misses", miss_cache_namespace or "", miss_cache_ttl_seconds
        )
        if miss_cache_ttl_seconds
        else None
    )
    verified: tuple[AcquisitionProvider, ...] = tuple(
        _VerifiedProvider(provider, max_bytes) for provider in providers
    )
    if cache is not None:
        verified = tuple(CachedProvider(provider, cache) for provider in verified)
    session = DownloadSession(
        verified,
        rights_confirmed,
        cooldown_seconds=retry_seconds,
        provider_concurrency=provider_concurrency,
        source_order=source_order,
    )
    root = _directory(root)
    document = _load(root)
    output = _directory(Path(document["output"]))
    stop = stop or threading.Event()
    started = time.monotonic()
    with (
        exclusive_lock(root / "queue.lock"),
        exclusive_lock(output / ".acquisition.lock"),
        closing(DownloadIndex(output, recheck_seconds=index_recheck_seconds)) as index,
    ):
        if (root / "cancelled").exists():
            return queue_status(root)
        ready: list[PlaylistItem] = []
        for key, item in document["jobs"].items():
            state = _reconcile(root, output, key, index, item.get("expected_duration_seconds"))
            if state["state"] == "pending" or (
                state["state"] == "retry" and state.get("next_retry", 0) <= time.time()
            ):
                ready.append(PlaylistItem(**item))
        # JSON keys are sorted by hash on disk. Assign turns in playlist order
        # before dispatch, never by the order in which worker threads wake up.
        if source_order != "ordered":
            ready.sort(key=lambda row: row.row_number)
        # Phone, playlist and release submissions each have their own one-row queue.
        # Their common output lock serializes the cursor across launcher processes.
        cursor = output / ".source-turn.json"
        turn = 0
        if ready and session.rotation_size > 1 and cursor.exists():
            # A damaged scheduling hint must not make a valid queue unrecoverable.
            try:
                saved = read_json(cursor, max_bytes=1024)
            except PlaylistDownloadError:
                saved = {}
            if saved.get("mode") == source_order and type(saved.get("next")) is int:
                turn = saved["next"] % session.rotation_size
        initial_turn = turn
        items = iter(ready)
        with ThreadPoolExecutor(
            max_workers=max_workers, thread_name_prefix="server-acquire"
        ) as pool:
            active: set[Future[None]] = set()
            exhausted = False
            while active or not exhausted:
                while len(active) < max_workers and not exhausted:
                    if (
                        stop.is_set()
                        or (root / "pause").exists()
                        or (root / "cancelled").exists()
                        or not session.available
                    ):
                        exhausted = True
                        break
                    item = next(items, None)
                    if item is None:
                        exhausted = True
                        break
                    active.add(
                        pool.submit(
                            _process,
                            root,
                            output,
                            item,
                            session,
                            max_attempts=max_attempts,
                            retry_seconds=retry_seconds,
                            max_bytes=max_bytes,
                            index=index,
                            turn=turn,
                        )
                    )
                    turn += 1
                if active:
                    done, active = wait(active, return_when=FIRST_COMPLETED)
                    for future in done:
                        future.result()
        if session.rotation_size > 1 and turn != initial_turn:
            write_json(cursor, {"mode": source_order, "next": turn % session.rotation_size})
        write_json(
            root / "runtime.json",
            {
                "schema_version": 1,
                "finished_unix": time.time(),
                "elapsed_seconds": round(time.monotonic() - started, 3),
                "workers": max_workers,
                "source_order": source_order,
                "providers": session.metrics(),
                "index": index.summary(),
                "miss_cache": cache.summary()
                if cache is not None
                else {"hits": 0, "stored": 0, "invalid": 0},
            },
        )
    return queue_status(root)


def retry_unsuccessful(root: Path, *, include_not_found: bool = False) -> dict[str, Any]:
    document = _load(root)
    with exclusive_lock(root / "queue.lock"):
        if (root / "cancelled").exists():
            raise PlaylistDownloadError("queue_cancelled")
        for key in document["jobs"]:
            state = _state(root, key)
            if state["state"] in {"failed", "retry"} or (
                include_not_found and state["state"] == "not_found"
            ):
                # Never reuse attempt directories or reset their monotonic sequence number.
                state.update(state="pending", attempts=state["attempts"], next_retry=0)
                state["attempt_budget_reset"] = state["attempts"]
                # An explicit operator retry must re-check previously missed sources.
                cache_root = root / "provider-misses"
                if cache_root.exists():
                    _directory(cache_root)
                    (cache_root / f"{key}.json").unlink(missing_ok=True)
                write_json(root / "jobs" / f"{key}.json", state)
    return queue_status(root)


def verify_downloads(root: Path, *, output: Path | None = None) -> dict[str, Any]:
    """Verify local bytes or the operator's durable handoff without network calls."""
    root = _directory(root)
    document = _load(root)
    output = _directory(output if output is not None else Path(document["output"]))
    with (
        exclusive_lock(root / "queue.lock"),
        exclusive_lock(output / ".acquisition.lock"),
        closing(DownloadIndex(output, recheck_seconds=0)) as index,
    ):
        for key, item in document["jobs"].items():
            _reconcile(root, output, key, index, item.get("expected_duration_seconds"))
        return {**queue_status(root), "index": index.summary()}
