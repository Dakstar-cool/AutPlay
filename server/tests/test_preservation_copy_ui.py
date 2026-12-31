"""The archive displays per-publication evidence without passing raw fingerprints to HTML."""

from typing import Any

import pytest
from autplay.web.preservation import archive_context
from autplay.web.renderer import AdminTemplateRenderer

COPY = {
    "provider": "youtube",
    "publication_id": "aBcd_1234-X",
    "digest": "a" * 64,
    "duration_ms": 180000,
    "full": True,
    "proof": "receipt",
}


def _render(locale: str = "en", **extra: Any) -> str:
    report = {
        "versions": [],
        "changes": [],
        "sources": [],
        "mode": "report",
        "worker": "disabled",
        "registry": "ok",
        "last_full": None,
        "last_partial": None,
        **extra,
    }
    context = archive_context(report)
    context.update(preservation=[], csrf_token="fixture", scan_operation_id="scan")
    return AdminTemplateRenderer().render(
        "acquisition_preservation.html", locale=locale, context=context
    )


def test_legacy_report_and_empty_copy_section() -> None:
    assert "archive-copies" not in _render()
    page = _render(copies={"recent": []})
    assert 'href="#archive-copies"' in page and 'id="archive-copies"' in page
    assert "No archive copies" in page


@pytest.mark.parametrize(
    ("locale", "proof", "missing", "notice", "duration"),
    [
        ("en", "Archive registry", "Missing publication ID", "first appeared", "180,000"),
        ("ru", "Реестр архива", "Нет ID публикации", "впервые появилась", "180\u00a0000"),
    ],
)
def test_copy_counts_and_shared_bytes(
    locale: str, proof: str, missing: str, notice: str, duration: str
) -> None:
    copies = {
        "total": 3,
        "ready": 2,
        "missing_id": 1,
        "missing_print": 1,
        "recent": [
            COPY,
            {**COPY, "provider": "soundcloud", "publication_id": "123456789"},
            {**COPY, "publication_id": "", "full": False, "proof": "registry"},
        ],
    }
    page = _render(locale, copies=copies).split('id="archive-copies"', 1)[1].split("</section>")[0]
    assert "<dd>3</dd>" in page and "<dd>2</dd>" in page and page.count("<dd>1</dd>") == 2
    assert page.count("a" * 64) == 3 and page.count(duration) == 3
    assert "YouTube" in page and "aBcd_1234-X" in page
    assert "SoundCloud" in page and "123456789" in page
    assert proof in page and page.count(missing) == 2
    assert notice in page and "Chromaprint" in page
    assert page.count("pill-warn") == 2 and page.count("pill-good") == 2


def test_only_fifty_recent_associations_without_payload() -> None:
    copies = {
        "total": 51,
        "recent": [
            {**COPY, "publication_id": f"test{i:07}", "fingerprint_payload": b"private-audio"}
            for i in range(51)
        ],
    }
    presentation = archive_context({"versions": [], "copies": copies})["archive"]["copies"]
    assert "private-audio" not in str(presentation)
    page = _render(copies=copies)
    assert "<dd>51</dd>" in page and "private-audio" not in page
    assert page.count("a" * 64) == 50 and "test0000049" in page and "test0000050" not in page


def test_copy_fields_cannot_expose_urls_or_arbitrary_text() -> None:
    private = "https://example.invalid/private"
    recent = [
        {**COPY, "publication_id": private},
        {**COPY, "publication_id": "search text"},
        {**COPY, "provider": "soundcloud", "publication_id": "artist/track"},
        {**COPY, "provider": "soundcloud", "publication_id": "0123456789"},
        *({**COPY, key: private} for key in ("provider", "duration_ms", "proof", "digest")),
    ]
    page = _render(copies={"recent": recent, "total": private})
    assert private not in page and "search text" not in page
    assert "artist/track" not in page and "0123456789" not in page
    assert "aBcd_1234-X" not in page and page.count("Missing publication ID") == 5
