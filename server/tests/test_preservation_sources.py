import json
import time
from pathlib import Path
from typing import Any
from uuid import UUID

import pytest
from autplay.adapters import preservation_sources as sources


@pytest.mark.parametrize("partial", [False, True])
def test_musicbrainz_validates_offsets_and_paces_pages(
    monkeypatch: pytest.MonkeyPatch, partial: bool
) -> None:
    requested: list[int] = []
    delays: list[float] = []

    def page(url: str) -> bytes:
        offset = int(url.split("offset=")[1])
        requested.append(offset)
        releases = [
            {"id": str(UUID(int=index)), "title": f"Release {index}", "status": "Withdrawn"}
            for index in range(offset, min(offset + 100, 100 if partial else 101))
        ]
        return json.dumps({"offset": offset, "count": 101, "releases": releases}).encode()

    monkeypatch.setattr(sources, "fetch", page)
    monkeypatch.setattr(sources, "_next_musicbrainz_request", 0.0)
    monkeypatch.setattr(time, "sleep", delays.append)
    monkeypatch.setattr(time, "monotonic", lambda: 5.0)
    if partial:
        with pytest.raises(sources.IncompleteResponse):
            list(sources.withdrawn_releases())
    else:
        rows = list(sources.withdrawn_releases())
        assert len(rows) == 101 and rows[-1]["title"] == "Release 100"
        assert rows[-1]["confidence"] == "review"
    assert requested == [0, 100]
    assert delays == pytest.approx([1.1])


def test_supplemental_feed_cannot_confirm_and_name_is_private(tmp_path: Path) -> None:
    directory = tmp_path / "feeds"
    directory.mkdir()
    (directory / "secret.json").write_text(json.dumps([next(sources.archive())]))
    name, read = list(sources.adapters(tmp_path))[-1]
    assert name.startswith("feed:") and "secret" not in name
    [item] = read()
    assert item["confidence"] == "review"


def test_musicbrainz_retries_only_the_failed_request(monkeypatch: pytest.MonkeyPatch) -> None:
    requested: list[int] = []
    progress: dict[str, Any] = {}

    def page(url: str) -> bytes:
        offset = int(url.split("offset=")[1])
        requested.append(offset)
        if len(requested) == 2:
            raise TimeoutError
        releases = [
            {"id": str(UUID(int=index)), "title": f"Release {index}", "status": "Withdrawn"}
            for index in range(offset, min(offset + 100, 101))
        ]
        return json.dumps({"offset": offset, "count": 101, "releases": releases}).encode()

    monkeypatch.setattr(sources, "fetch", page)
    monkeypatch.setattr(sources, "_next_musicbrainz_request", 0.0)
    monkeypatch.setattr(time, "sleep", lambda delay: None)
    with pytest.raises(TimeoutError):
        list(sources.withdrawn_releases(progress=progress))
    restored = list(sources.withdrawn_releases(progress=progress))
    assert requested == [0, 100, 100]
    assert len({item["event"] for item in restored}) == 101
