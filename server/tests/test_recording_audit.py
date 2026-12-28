import hashlib
import json
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock

import numpy as np
import pytest
from autplay.adapters.media.recording_audit import (
    RATE,
    Edition,
    analyze_samples,
    audience_windows,
    candidate_editions,
    match_fragment,
    valid_isrc,
)
from autplay.domain.vault import MediaValidationError
from autplay.entrypoints import recording_audit as cli
from autplay.ports.track_metadata import MetadataProviderError
from pydantic import SecretStr


def test_audience_windows_require_sustained_diffuse_midrange() -> None:
    rng = np.random.default_rng(42)
    noise = rng.normal(0, 0.12, 12 * RATE).astype(np.float32)
    spectrum = np.fft.rfft(noise)
    hz = np.fft.rfftfreq(noise.size, 1 / RATE)
    spectrum[(hz < 580) | (hz > 3900)] = 0
    crowd = np.fft.irfft(spectrum).astype(np.float32)
    silence = np.zeros_like(noise)
    tone = np.sin(2 * np.pi * 850 * np.arange(noise.size) / RATE).astype(np.float32)
    assert audience_windows(np.concatenate((crowd, silence, crowd))) == (12, 12)
    assert audience_windows(np.concatenate((crowd, silence))) == (12, 0)
    assert audience_windows(np.concatenate((noise, tone))) == (0, 0)
    assert audience_windows(crowd) == (0, 0)


def test_noise_and_silence_are_different() -> None:
    rng = np.random.default_rng(42)
    audio = rng.normal(0, 0.13, 14 * RATE).astype(np.float32)
    silence = np.zeros(3 * RATE, dtype=np.float32)
    clean = analyze_samples(np.concatenate((audio, silence)))
    assert not clean.reasons and clean.floor_dbfs is None
    hiss = rng.normal(0, 0.01, 3 * RATE).astype(np.float32)
    result = analyze_samples(np.concatenate((audio, hiss)))
    assert result.reasons == ("steady_noise",)
    assert result.noise_at_seconds is not None and 14 <= result.noise_at_seconds < 15
    assert result.floor_dbfs == pytest.approx(-40, abs=1)
    tone = (0.015 * np.sin(np.arange(3 * RATE) * 0.05)).astype(np.float32)
    assert not analyze_samples(np.concatenate((audio, tone))).reasons
    assert not analyze_samples(np.concatenate((audio, hiss * 0.01))).reasons


@pytest.mark.parametrize("delay", [63, 137, 280])
def test_persistent_echo(delay: int) -> None:
    signal = np.random.default_rng(delay).normal(0, 0.12, 24 * RATE).astype(np.float32)
    assert not analyze_samples(signal).reasons
    lag = round(delay * RATE / 1000)
    signal[lag:] += 0.35 * signal[:-lag]
    result = analyze_samples(signal)
    assert result.echo_delay_ms == pytest.approx(delay, abs=0.1)
    assert result.reasons == ("repeated_echo",)


def test_no_fabricated_measurement() -> None:
    with pytest.raises(ValueError):
        analyze_samples(np.full(RATE, np.nan, dtype=np.float32))
    result = analyze_samples(np.zeros(RATE, dtype=np.float32))
    assert result.echo_support is None and result.floor_dbfs is None


def test_unknown_offset_and_partial_match() -> None:
    rng = np.random.default_rng(43)
    full = rng.integers(0, 2**32, 1800, dtype=np.uint32)
    excerpt = full[421:641] ^ np.uint32(7)
    found = match_fragment(full, excerpt)
    assert found and found.matched and found.offset_words == 421
    excerpt[:70] = full[:70]
    fragment = match_fragment(full, excerpt)
    assert fragment and not fragment.matched
    assert match_fragment(full, excerpt[:20]) is None
    assert match_fragment(full, np.zeros(220, dtype=np.uint32)) is None
    assert match_fragment(excerpt, full) is None


def test_catalog_is_tentative_and_keeps_ambiguity() -> None:
    row = Edition("One", "Same", "First", 100, "GBABC2000001", "release-1")
    alt = replace(row, isrc="GBABC2000002", album="Second")
    catalog = [
        row,
        alt,
        replace(row, artist="Two"),
        replace(row, title="Same (Live)"),
        replace(row, duration_seconds=115),
        replace(row, isrc="invalid"),
    ]
    assert candidate_editions(catalog, "ONE", "Same!", 102) == [row, alt]
    assert not candidate_editions(catalog, "ONE", "Same", 102.1)
    assert valid_isrc("gb-ABC-20-00001") == row.isrc
    assert valid_isrc("TOCP-66195") is None
    assert candidate_editions([replace(row, artist="Tiësto")], "Tiesto", "Same", 100)
    assert not candidate_editions([replace(row, artist="Май")], "Маи", "Same", 100)


def test_source_fields_require_receipt_bound_to_exact_audio(tmp_path: Path) -> None:
    audio = tmp_path / "hitmo" / "One - Song.mp3"
    audio.parent.mkdir()
    audio.write_bytes(b"fixture")
    data = {
        "schema_version": 1,
        "provider": "hitmo",
        "filename": audio.name,
        "bytes": 7,
        "sha256": hashlib.sha256(b"fixture").hexdigest(),
        "source_metadata": {
            "fields": {"title": "Song (cover)"},
            "external_ids": {"isrc": "GBABC2000001"},
        },
    }
    (tmp_path / "receipt.json").write_text(json.dumps(data))
    assert cli.receipt_fields(audio) == ({"title": "Song (cover)"}, "GBABC2000001")
    audio.write_bytes(b"changed")
    assert cli.receipt_fields(audio) == ({}, None)


def test_filename_and_catalog_cannot_replace_missing_isrc(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(cli, "embedded_tags", lambda _: {"tsrc": "TOCP-66195"})
    signal = analyze_samples(np.zeros(15 * RATE, dtype=np.float32))
    monkeypatch.setattr(cli, "inspect_signal", lambda _: signal)
    row = Edition("One", "Song", "Studio", 15, "GBABC2000001", "release")
    result = cli.audit_file(Path("One - Song.mp3"), [row], None)
    assert result["invalid_isrc"] and not result["embedded_isrc"]
    assert result["catalog_basis"] == "filename" and result["catalog_candidates"]
    assert "fragment" not in result


def test_lookup_is_opt_in_and_does_not_replace_local_results(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    file = tmp_path / "Song.mp3"
    file.touch()
    factory = Mock()
    factory.return_value.acoustid_matches.side_effect = MetadataProviderError(
        "metadata_acoustid_unavailable", retryable=False
    )
    monkeypatch.setattr(cli, "MusicBrainzMetadataProvider", factory)
    monkeypatch.setattr(cli, "audit_file", lambda *args: {"signal": {"seconds": 234.8}})
    monkeypatch.setattr(cli, "acoustid_fingerprint", lambda p: "opaque-fingerprint")
    monkeypatch.setattr(cli, "audit_acoustid_keys", lambda: (SecretStr("key"), SecretStr("user")))
    assert cli.main([str(file)]) == 0
    factory.assert_not_called()
    assert cli.main([str(file), "--acoustid"]) == 1
    factory.return_value.acoustid_matches.assert_called_once_with(
        "opaque-fingerprint", 234, "key", user_key="user"
    )
    result = json.loads(capsys.readouterr().out.splitlines()[-1])
    assert result == {
        "signal": {"seconds": 234.8},
        "acoustid_error": "metadata_acoustid_unavailable",
    }


def test_folder_continues_after_corrupt_recording(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    def fake(path: Path, editions: list[Edition], reference: Path | None) -> dict[str, str]:
        if path.name == "1.mp3":
            raise MediaValidationError()
        return {"ok": path.name}

    for name in ("1.mp3", "2.m4a", "3.txt"):
        (tmp_path / name).touch()
    monkeypatch.setattr(cli, "audit_file", fake)
    assert cli.main([str(tmp_path)]) == 1
    lines = capsys.readouterr().out.splitlines()
    assert len(lines) == 2 and "analysis_failed" in lines[0] and "2.m4a" in lines[1]
