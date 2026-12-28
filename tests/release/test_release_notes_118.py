"""Public 1.1.8 summary and the exact Android/Sona stable asset set, without network I/O."""

from pathlib import Path

import pytest

from scripts import github_release as publisher

NOTES = Path(__file__).resolve().parents[2] / "docs/release/RELEASE_NOTES_1.1.8.md"
TAG = "v1.1.8"
SERVER = "autplay-server-v1.1.8.docker.tar.gz"
ANDROID = "autplay-1.1.8-production.apk"


def section(notes: str, heading: str) -> list[str]:
    lines = notes.splitlines()
    title = f"## {heading}"
    assert lines.count(title) == 1
    items = []
    for line in lines[lines.index(title) + 1 :]:
        if line.startswith("#"):
            break
        if line.strip():
            assert line.startswith("- ")
            items.append(line[2:].strip())
    return items


def test_118_update_summary_fits_android_without_truncation() -> None:
    notes = NOTES.read_text(encoding="utf-8")
    highlights = section(notes, "Что нового")
    assert 1 <= len(highlights) <= 3
    assert len(set(highlights)) == len(highlights)
    for text in highlights:
        # The Android parser counts UTF-16 code units and renders plain text.
        assert 1 <= len(text.encode("utf-16-le")) // 2 <= 110
        assert not text.endswith(("…", "..."))
    assert any(section(notes, "Исправления"))


def test_118_separate_server_link_does_not_change_android_summary() -> None:
    allowed = publisher.packages(TAG, prerelease=False)
    assert set(allowed) == {ANDROID, SERVER}
    publisher.validate_names({ANDROID, SERVER}, allowed, prerelease=False)
    notes = NOTES.read_text(encoding="utf-8")
    linked = publisher.notes_with_server(notes, SERVER, TAG, allowed[SERVER])
    assert linked.count(f"/releases/download/{TAG}/{SERVER})") == 1
    assert "Серверный пакет Sona" in allowed[SERVER] and allowed[SERVER] in linked
    assert publisher.notes_with_server(linked, SERVER, TAG, allowed[SERVER]) == linked
    assert section(linked, "Что нового") == section(notes, "Что нового")


@pytest.mark.parametrize("names", [{ANDROID}, {SERVER}, {ANDROID, SERVER, "SHA256SUMS"}])
def test_118_missing_package_or_extra_evidence_is_rejected(names: set[str]) -> None:
    with pytest.raises(ValueError):
        publisher.validate_names(names, publisher.packages(TAG, prerelease=False), prerelease=False)
