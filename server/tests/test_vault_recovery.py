"""Version and duration gates are additional safeguards, never identity keys."""

import pytest
from autplay.application.vault_recovery import _compatible


@pytest.mark.parametrize(
    ("expected", "actual", "search", "allowed"),
    [
        (180000, 182000, False, True),
        (180000, 182001, False, False),
        (180000, 183600, True, True),
        (180000, 183601, True, False),
        (None, 180000, False, False),
        (180000, 0, False, False),
        (1300000, 1300000, True, False),
    ],
)
def test_measured_duration(expected: int | None, actual: int, search: bool, allowed: bool) -> None:
    assert (
        _compatible(
            "Original",
            "Artist",
            expected,
            "Original",
            "Artist",
            actual,
            None,
            "UNKNOWN",
            search=search,
        )
        is allowed
    )


@pytest.mark.parametrize(
    ("title", "artist", "version", "kind"),
    [
        ("Original", "Artist", "live", "UNKNOWN"),
        ("Original", "Artist", "club remix", "UNKNOWN"),
        ("Original", "Artist", None, "LIVE"),
        ("Original", "Other", None, "UNKNOWN"),
        ("Original radio edit", "Artist", None, "UNKNOWN"),
    ],
)
def test_reject_conflicting_versions(
    title: str, artist: str, version: str | None, kind: str
) -> None:
    assert not _compatible(
        "Original",
        "Artist",
        180000,
        title,
        artist,
        180000,
        version,
        kind,
        search=True,
    )
