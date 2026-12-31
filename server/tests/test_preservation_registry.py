import hashlib
import json
import os
import shutil
import subprocess
import wave
from collections.abc import Callable
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock
from uuid import UUID, uuid4

import mutagen
import numpy as np
import pytest
from autplay.adapters.media.preservation_acoustics import full_chromaprint
from autplay.application import preservation_registry
from autplay.application.preservation_copies import full_print
from autplay.application.preservation_registry import ProbeCache, resolve_original, scan_registry
from autplay.application.preservation_versions import compare_versions, version_candidates
from mutagen.id3 import TIT2, TPE1, TXXX


def _signal(path: Path, hz: int, *, seconds: int = 1) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as stream:
        stream.setparams((1, 2, 8000, 0, "NONE", "NONE"))
        t = np.arange(8000 * seconds) / 8000
        sweep = np.sin(2 * np.pi * (hz * t + 38 * t**2))
        stream.writeframes((15000 * sweep).astype("<i2").tobytes())


def test_archival_decoder_seeks_to_tail_index_and_keeps_short_recordings(tmp_path: Path) -> None:
    source = tmp_path / "sweep.wav"
    encoded = tmp_path / "short.m4a"
    _signal(source, 100, seconds=25)
    subprocess.run(
        ["ffmpeg", "-v", "error", "-nostdin", "-i", str(source), "-c:a", "aac", str(encoded)],
        check=True,
        timeout=30,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    raw = encoded.read_bytes()
    assert raw.index(b"mdat") < raw.index(b"moov")
    result = full_chromaprint(encoded, hashlib.sha256(raw).hexdigest())
    assert result and full_print(result, 25000) == result
    assert full_print(result, 26000) is None


def test_archival_decoder_rejects_partial_pcm_after_a_late_error(tmp_path: Path) -> None:
    source = tmp_path / "truncated.wav"
    _signal(source, 100, seconds=25)
    # Enough PCM remains for fpcalc to succeed even though FFmpeg fails at EOF.
    truncated = source.read_bytes()[:-1000]
    source.write_bytes(truncated)
    assert full_chromaprint(source, hashlib.sha256(truncated).hexdigest()) is None


@pytest.mark.parametrize("timeout", [False, True])
def test_failed_fpcalc_stops_the_decoder(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, timeout: bool
) -> None:
    source = tmp_path / "input.wav"
    _signal(source, 100)
    monkeypatch.setattr(shutil, "which", lambda name: name)
    process = MagicMock()
    decoder = process.return_value.__enter__.return_value
    decoder.poll.return_value = None
    monkeypatch.setattr(subprocess, "Popen", process)
    calculate = MagicMock(return_value=subprocess.CompletedProcess(["fpcalc"], 1, b"x" * 60))
    if timeout:
        calculate.side_effect = subprocess.TimeoutExpired("fpcalc", 120)
    monkeypatch.setattr(subprocess, "run", calculate)
    assert full_chromaprint(source, hashlib.sha256(source.read_bytes()).hexdigest()) is None
    assert calculate.call_args.kwargs["stdin"] is decoder.stdout
    decoder.kill.assert_called_once_with()
    process.return_value.__exit__.assert_called_once()


def test_decoded_signal_is_independent_of_tags_and_never_grants_rights(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, local_grant="owner-grant")
    path = tmp_path / "owned/Artist/Original/Title.wav"
    _signal(path, 300)
    cache = ProbeCache()
    [original] = scan_registry(tmp_path, owner, cache=cache).values()
    assert original["acoustic_algorithm"] == "spectrum-v1"
    assert len(original["acoustic_hash"]) == 64
    assert "fingerprint" not in original and "uploaded_at" not in original
    tag = mutagen.File(path)
    tag.add_tags()
    frame: Callable[..., Any] = TXXX
    tag.tags.add(frame(encoding=3, desc="Acoustid Fingerprint", text="tag-data"))
    tag.save()
    [retagged] = scan_registry(tmp_path, owner, cache=cache).values()
    assert retagged["sha256"] != original["sha256"]
    assert retagged["acoustic_hash"] == original["acoustic_hash"]
    assert retagged["fingerprint"] == hashlib.sha256(b"tag-data").hexdigest()
    _signal(path, 1100)
    [changed] = scan_registry(tmp_path, owner, cache=cache).values()
    assert changed["acoustic_hash"] != original["acoustic_hash"]
    monkeypatch.setattr(preservation_registry, "acoustic_evidence", lambda *_: None)
    assert changed == next(iter(scan_registry(tmp_path, owner, cache=cache).values()))
    [without] = scan_registry(tmp_path, owner).values()
    assert not {"acoustic_hash", "acoustic_algorithm"} & without.keys()
    assert resolve_original(tmp_path, owner, changed) == path
    with pytest.raises(ValueError, match="file_changed"):
        resolve_original(tmp_path, owner, original)
    _connect(tmp_path, owner)
    with pytest.raises(ValueError, match="permission_revoked"):
        resolve_original(tmp_path, owner, changed)


def test_library_provenance_fields_and_optional_decoder(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    stamps = {
        "provider": "source-1",
        "provider_object_id": "recording_7",
        "official": True,
        "uploaded_at": "2025-01-02T03:04:05.001+03:00",
        "published_at": "2025-02-20T01:02:03Z",
        "release_date": "2025-03-04",
    }
    track = _track(tmp_path) | stamps
    _catalog(tmp_path, owner, track)
    [silent] = scan_registry(tmp_path, owner).values()
    assert not {"acoustic_hash", "acoustic_algorithm"} & silent.keys()
    assert {key: silent[key] for key in stamps} == stamps
    path = tmp_path / "library/t1.wav"
    _signal(path, 400, seconds=12)
    track.update(sha256=hashlib.sha256(path.read_bytes()).hexdigest(), duration_ms=12000)
    _catalog(tmp_path, owner, track)
    [decoded] = scan_registry(tmp_path, owner).values()
    assert decoded["acoustic_algorithm"] in {"chromaprint-1-120s", "spectrum-v1"}
    assert resolve_original(tmp_path, owner, decoded) == path
    monkeypatch.setattr(preservation_registry, "acoustic_evidence", lambda *_: pytest.fail())
    _catalog(tmp_path, owner, dict(track, allow_vault=False))
    [denied] = scan_registry(tmp_path, owner).values()
    assert "acoustic_hash" not in denied and not denied["allow_vault"]


@pytest.mark.parametrize(
    "values",
    [
        {"official": "true"},
        {"official": 1},
        {"provider": "https://invalid.test"},
        {"provider_object_id": "unscoped"},
        {"provider": "soundcloud", "provider_object_id": "artist/../track"},
        {"provider": "soundcloud", "provider_object_id": "artist/track?secret=1"},
        {"provider": "other", "provider_object_id": "artist/track"},
        {
            "object_id": "artist/track",
            "provider": "soundcloud",
            "provider_object_id": "artist/track",
        },
        {"provider_object_id": "../bad"},
        {"uploaded_at": "2026-02-29"},
        {"uploaded_at": "2025-04-04T10:00:00"},
        {"published_at": "2025-04-04T10:00:00+12:61"},
        {"release_date": 2024},
        {"acoustic_hash": "0" * 64},
    ],
)
def test_unsafe_or_forged_catalog_metadata(tmp_path: Path, values: dict[str, Any]) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    _catalog(tmp_path, owner, _track(tmp_path) | values)
    with pytest.raises(ValueError, match="registry_invalid"):
        scan_registry(tmp_path, owner)


@pytest.mark.parametrize(
    ("first", "provider", "external_id"),
    [
        ({"provider": "Publisher", "provider_object_id": "external"}, "PUBLISHER", "external"),
        ({"provider": "Publisher"}, "publisher", "t1"),
        ({"provider": "YouTube", "provider_object_id": "_1234567890"}, "youtube", "_1234567890"),
        (
            {"provider": "SoundCloud", "provider_object_id": "artist/track"},
            "soundcloud",
            "artist/track",
        ),
        ({}, "Library", "t1"),
    ],
)
def test_duplicate_origin_cannot_replace_registry_or_authorize_queued_job(
    tmp_path: Path, first: dict[str, str], provider: str, external_id: str
) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    track = _track(tmp_path) | first
    _catalog(tmp_path, owner, track)
    [original] = scan_registry(tmp_path, owner).values()
    assert resolve_original(tmp_path, owner, original) == tmp_path / "library/t1.wav"
    snapshot = (tmp_path / "registry.json").read_bytes()
    duplicate = dict(
        track,
        object_id="t2",
        sha256=_wav(tmp_path / "library/t2.wav", 9),
        provider=provider,
        provider_object_id=external_id,
    )
    for pair in ((track, duplicate), (duplicate, track)):
        _catalog(tmp_path, owner, *pair)
        with pytest.raises(ValueError, match="registry_invalid"):
            scan_registry(tmp_path, owner)
        with pytest.raises(ValueError, match="registry_invalid"):
            resolve_original(tmp_path, owner, original)
        assert (tmp_path / "registry.json").read_bytes() == snapshot


def test_provider_identity_is_scoped_and_object_ids_are_case_sensitive(tmp_path: Path) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True, local_grant="owned")
    _wav(tmp_path / "owned/Artist/Original/Title.wav")
    track = _track(tmp_path)
    _catalog(
        tmp_path,
        owner,
        track,
        dict(
            track,
            object_id="t2",
            provider="Provider",
            provider_object_id="t1",
            sha256=_wav(tmp_path / "library/t2.wav", 8),
        ),
        dict(
            track,
            object_id="t3",
            provider="provider",
            provider_object_id="T1",
            sha256=_wav(tmp_path / "library/t3.wav", 9),
        ),
    )
    entries = scan_registry(tmp_path, owner)
    assert len(entries) == 4 and all(row["allow_vault"] for row in entries.values())
    assert scan_registry(tmp_path, owner) == entries


def _wav(path: Path, sample: int = 0) -> str:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as stream:
        stream.setparams((1, 2, 8000, 0, "NONE", "NONE"))
        stream.writeframes(bytes([sample, 0]) * 8000)
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _connect(root: Path, owner: UUID, **values: Any) -> None:
    (root / "connections.json").write_text(json.dumps({"owner": str(owner), **values}))


def _catalog(root: Path, owner: UUID, *tracks: dict[str, Any]) -> None:
    (root / "catalog.json").write_text(
        json.dumps({"owner": str(owner), "complete": True, "tracks": tracks})
    )


def _track(root: Path) -> dict[str, Any]:
    return {
        "object_id": "t1",
        "artist": "Artist",
        "title": "Title",
        "version": "Original",
        "edition_id": "edition-1",
        "sha256": _wav(root / "library/t1.wav"),
        "duration_ms": 1000,
        "allow_vault": True,
        "grant_id": "license-1",
        "expires_at": "2099-01-01T00:00:00Z",
    }


def test_owned_directory_enrollment_read_only_and_refresh(tmp_path: Path) -> None:
    owner = uuid4()
    path = tmp_path / "owned/Artist/Original/Title.wav"
    digest = _wav(path)
    assert scan_registry(tmp_path, owner) == {}
    _connect(tmp_path, owner, local_grant="owner-grant")
    [original] = scan_registry(tmp_path, owner, publish=False).values()
    assert not (tmp_path / "registry.json").exists()
    assert original["allow_vault"] is True
    assert original["sha256"] == digest
    assert original["duration_ms"] == 1000
    assert original["provenance"] == "owner_file"
    assert original["source"] == "local"
    assert not {"candidate_id", "rights_url"} & original.keys()
    assert str(tmp_path) not in str(original)
    assert resolve_original(tmp_path, owner, original) == path
    assert not (tmp_path / "registry.json").exists()
    _wav(tmp_path / "owned/Artist/Remaster/Title.wav", 1)
    rows = scan_registry(tmp_path, owner)
    assert len(rows) == 2
    assert len({row["edition_id"] for row in rows.values()}) == 2
    assert len({row["sha256"] for row in rows.values()}) == 2
    for event, row in rows.items():
        assert row["candidate_events"] == sorted(rows.keys() - {event})
    assert resolve_original(tmp_path, owner, original) == path
    published = tmp_path / "registry.json"
    stamp = published.stat().st_mtime_ns
    assert scan_registry(tmp_path, owner) == rows
    assert published.stat().st_mtime_ns == stamp
    _wav(path, 2)
    with pytest.raises(ValueError, match="file_changed"):
        resolve_original(tmp_path, owner, original)
    updated = scan_registry(tmp_path, owner)[original["event"]]
    assert updated["sha256"] != digest
    assert updated["grant_id"] == original["grant_id"]
    _connect(tmp_path, owner)
    with pytest.raises(ValueError, match="permission_revoked"):
        resolve_original(tmp_path, owner, updated)


def test_owned_version_tags_and_unknown_edition(tmp_path: Path) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, local_grant="owner-grant")
    path = tmp_path / "owned/sample.wav"
    _wav(path)
    [row] = scan_registry(tmp_path, owner).values()
    assert row["review_reason"] == "edition_unconfirmed"
    tagged = mutagen.File(path)
    tagged.add_tags()
    frames: list[tuple[Callable[..., Any], dict[str, str]]] = [
        (TPE1, {"text": "Artist"}),
        (TIT2, {"text": "Title"}),
        (TXXX, {"desc": "VERSION", "text": "Original"}),
    ]
    for frame, fields in frames:
        tagged.tags.add(frame(encoding=3, **fields))
    tagged.save()
    [row] = scan_registry(tmp_path, owner).values()
    assert row["artist"] == "Artist"
    assert row["version"] == "Original"
    assert row["allow_vault"]


def test_registry_fails_closed_on_partial_or_malformed_input(tmp_path: Path) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    track = _track(tmp_path)
    _catalog(tmp_path, owner, track)
    [row] = scan_registry(tmp_path, owner).values()
    path = tmp_path / "registry.json"
    snapshot = path.read_bytes()
    assert row["allow_vault"]
    assert resolve_original(tmp_path, owner, row) == tmp_path / "library/t1.wav"
    with pytest.raises(ValueError, match="registry_owner_mismatch"):
        scan_registry(tmp_path, uuid4())
    for bad in (
        track,
        dict(track, object_id="../outside"),
        dict(track, object_id="t2", allow_vault="false"),
        dict(track, object_id="t2", expires_at="2030-01-01"),
        dict(track, object_id="t2", duration_ms=True),
        dict(track, object_id="t2", sha256="a" * 63),
        dict(track, object_id="t2", title="https://invalid.test/?secret=1"),
    ):
        _catalog(tmp_path, owner, track, bad)
        with pytest.raises(ValueError, match="registry_invalid"):
            scan_registry(tmp_path, owner)
        with pytest.raises(ValueError, match="registry_invalid"):
            resolve_original(tmp_path, owner, row)
        assert path.read_bytes() == snapshot
    (tmp_path / "catalog.json").write_text(
        json.dumps({"owner": str(owner), "complete": False, "tracks": []})
    )
    with pytest.raises(ValueError, match="registry_invalid"):
        scan_registry(tmp_path, owner)
    assert path.read_bytes() == snapshot
    (tmp_path / "catalog.json").unlink()
    with pytest.raises(ValueError, match="registry_unavailable"):
        resolve_original(tmp_path, owner, row)


def test_missing_changed_and_replaced_catalog_object(tmp_path: Path) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    track = _track(tmp_path)
    _catalog(tmp_path, owner, track)
    [original] = scan_registry(tmp_path, owner).values()
    source = tmp_path / "library/t1.wav"
    source.unlink()
    with pytest.raises(ValueError, match="file_missing"):
        resolve_original(tmp_path, owner, original)
    source.write_bytes(b"bad")
    with pytest.raises(ValueError, match="file_changed"):
        resolve_original(tmp_path, owner, original)
    _wav(source)
    _catalog(tmp_path, owner, dict(track, grant_id="replacement"))
    with pytest.raises(ValueError, match="source_changed"):
        resolve_original(tmp_path, owner, original)


def test_scan_cache_skips_unchanged_files_but_never_skips_guard(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    track = _track(tmp_path)
    _catalog(tmp_path, owner, track)
    cache = ProbeCache()
    calls = 0
    inspect = preservation_registry._inspect

    def counted(path: Path, digest: str | None, *, acoustic: bool = False) -> dict[str, Any]:
        nonlocal calls
        calls += 1
        return inspect(path, digest, acoustic=acoustic)

    monkeypatch.setattr(preservation_registry, "_inspect", counted)
    [original] = scan_registry(tmp_path, owner, cache=cache).values()
    scan_registry(tmp_path, owner, cache=cache)
    assert calls == 1
    path = resolve_original(tmp_path, owner, original)
    assert calls == 2
    previous = path.stat()
    _wav(path, 1)
    os.utime(path, ns=(previous.st_atime_ns, previous.st_mtime_ns + 2_000_000_000))
    [changed] = scan_registry(tmp_path, owner, cache=cache).values()
    assert calls == 3 and changed["review_reason"] == "file_changed"
    _catalog(tmp_path, owner, dict(track, revoked=True))
    [revoked] = scan_registry(tmp_path, owner, cache=cache).values()
    assert calls == 3 and revoked["review_reason"] == "permission_revoked"


@pytest.mark.parametrize(
    ("change", "code"),
    [
        ({"allow_vault": False}, "permission_unconfirmed"),
        ({"grant_id": None}, "permission_unconfirmed"),
        ({"revoked": True}, "permission_revoked"),
        ({"expires_at": "2000-01-01T00:00:00Z"}, "permission_expired"),
        ({"edition_id": None}, "edition_unconfirmed"),
        ({"sha256": None}, "hash_unknown"),
        ({"sha256": "a" * 64}, "file_changed"),
        ({"duration_ms": 999}, "version_conflict"),
        ({"tracklist": ["Other title"], "track_number": 1}, "version_conflict"),
    ],
)
def test_library_guard_rechecks_permissions_and_identity(
    tmp_path: Path, change: dict[str, Any], code: str
) -> None:
    owner = uuid4()
    _connect(tmp_path, owner, library=True)
    track = _track(tmp_path)
    _catalog(tmp_path, owner, track)
    [original] = scan_registry(tmp_path, owner).values()
    changed = {key: value for key, value in (track | change).items() if value is not None}
    _catalog(tmp_path, owner, changed)
    [updated] = scan_registry(tmp_path, owner).values()
    assert updated["event"] == original["event"]
    assert not updated["allow_vault"]
    assert updated["review_reason"] == code
    with pytest.raises(ValueError, match=code):
        resolve_original(tmp_path, owner, original)


@pytest.mark.parametrize(
    ("version", "alternate"),
    [
        ("Explicit", "Clean"),
        ("Original master", "Remastered"),
        ("Album version", "Radio edit"),
        ("Original mix", "Remix"),
        ("Original recording", "Re-recording"),
    ],
)
def test_version_label_prevents_substitution(version: str, alternate: str) -> None:
    original = {"title": "Title", "version": version, "fingerprint": "same"}
    candidate = {"title": f"Title ({alternate})", "fingerprint": "same"}
    alternatives = version_candidates({"a": original, "b": candidate, "c": {"title": "Other"}})
    assert alternatives == {"a": ["b"], "b": ["a"], "c": []}
    assert set(compare_versions(original, candidate)) == {"title", "version"}


def test_compare_identity_even_when_bytes_match() -> None:
    original = {
        "artist": "Artist",
        "year": 2000,
        "recording_id": str(uuid4()),
        "release_id": str(uuid4()),
        "isrc": "USABC0100001",
        "fingerprint": "f1",
        "sha256": "a" * 64,
    }
    alternative = {
        "artist": "Artist II",
        "year": 2020,
        "recording_id": str(uuid4()),
        "release_id": str(uuid4()),
        "isrc": "USABC0100002",
        "fingerprint": "f2",
        "sha256": "a" * 64,
    }
    assert set(compare_versions(original, alternative)) == set(original) - {"sha256"}
