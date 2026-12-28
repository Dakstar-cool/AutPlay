"""Only automatic favorites additions must skip covers, including resumed plans."""

from typing import Any
from unittest.mock import MagicMock, Mock
from uuid import uuid4

import pytest
from autplay.application import playlist_vault as vault
from autplay.domain.music_variations import cover_evidence, has_cover_label


@pytest.mark.parametrize(
    "title",
    [
        "Song (Cover)",
        "Song [piano cover]",
        "Song \u2013 Cover by Someone",
        "Song #cover",
        "Song (Originally performed by One)",
        "Песня (кавер на Группу)",
        "Песня (КАВЕР-версия)",  # noqa: RUF001
        "Песня (кавер) (feat. Guest)",
        "Song (ＣＯＶＥＲ)",  # noqa: RUF001
        "Song (co\u200bver)",
        "Guitar Covers",
        "A Tribute to One",
        "Song (перепевка)",
        "Песня (сovеr)",  # noqa: RUF001
        "Песня [К.А.В.Е.Р.]",  # noqa: RUF001
        "Song (c o v e r)",
        "Song (originally sung by One)",
        "Повтор (песня группы Кино)",
        "Другой перепел песню группы",
        "Song (orig. One)",
        "Трек (трибьют группе)",
    ],
)
def test_cover_labels(title: str) -> None:
    assert has_cover_label(title)


@pytest.mark.parametrize(
    "title",
    [
        "Cover Me",
        "Undercover",
        "Discover",
        "The Cover Girl",
        "Каверзный вопрос",
        "Song (feat. Cover Drive)",
        "Song (ft. Guest)",
        "Song [Remix]",
        "Song (Acoustic)",
        "Song (feat. Cover Me)",
        "Песня (оригинал 1988)",
        "Song (original mix)",
    ],
)
def test_titles_and_guests_are_not_covers(title: str) -> None:
    assert not has_cover_label(title)


def test_undisclosed_cover_requires_specific_evidence() -> None:
    assert cover_evidence({"filename": "One - Song (C.O.V.E.R.).mp3"}) == "cover_label"
    assert cover_evidence({"performance_role": "COVER"}) == "declared_cover"
    assert cover_evidence({"album": {"name": "Vocal Covers"}}) == "cover_label"
    assert cover_evidence({"description": "New single.\nMy cover of One."}) == "cover_description"
    assert not cover_evidence({"description": "Cover art by One. More covers on our channel"})
    assert not cover_evidence({"description": "Это не кавер на песню группы"})
    assert not cover_evidence({"artist": "Гости из будущего", "title": "Зима в сердце"})
    assert not cover_evidence({"artist": "Другой feat. Моя Мишель", "title": "Зима в сердце"})
    assert cover_evidence({"filename": "Ария - Беспечный ангел.mp3"}) == "reviewed_cover"


def test_reviewed_pairs_are_scoped_to_automatic_extras() -> None:
    song = {"artist": "Моя Мишель", "title": "Зима в сердце"}
    guest = {"artist": "Моя Мишель feat. Другой", "title": "Зима в сердце"}
    other = {"artist": "Моя Мишель", "title": "Другая песня (feat. Гость)"}
    present = Mock(return_value=False)
    assert vault.choose_candidates(
        [song, guest, other], "Моя Мишель", favorites=True, present=present, limit=1
    ) == [other]
    assert vault.choose_candidates([song], "Моя Мишель", present=present) == [song]


def test_dont_spend_quota_or_duplicate_key_on_cover() -> None:
    solo = {"artist": "One", "title": "A"}
    duet = {"artist": "One, Two", "title": "B", "_primary_artist": "One"}
    guest = {"artist": "One feat. Three", "title": "C"}
    rows: list[dict[str, Any]] = [
        solo | {"_album": "Covers"},
        solo | {"version": "cover"},
        solo | {"is_cover": True},
        solo | {"title": "A (cover)"},
        solo | {"album": "Каверы"},
        duet | {"_primary_artist": "Two"},
        solo,
        duet,
        guest,
        solo | {"title": "D"},
    ]
    present = Mock(return_value=False)
    assert vault.choose_candidates(rows, "One", favorites=True, present=present, limit=3) == [
        solo,
        duet,
        guest,
    ]
    assert present.call_count == 3
    assert vault.choose_candidates(rows, "One", title="A (cover)", present=present) == [rows[3]]
    assert vault.choose_candidates([rows[0]], "One", present=present) == [rows[0]]


def test_resume_checks_old_favorites_plan_only(monkeypatch: pytest.MonkeyPatch) -> None:
    sessions, search, acquire = MagicMock(), Mock(), Mock()
    monkeypatch.setattr(
        vault,
        "_favorites_members",
        lambda *_: [{"liked": True, "artist_id": None, "artist": "One", "title": "Old"}],
    )
    handler = vault.PlaylistVaultHandler(sessions, search, acquire)
    original = {"artist": "One", "title": "New (feat. Two)"}
    blocked = {"artist": "One", "title": "New (cover)"}
    payload: dict[str, Any] = dict(
        import_job=str(uuid4()), artist="One", artist_key="name:one", limit=3
    )
    lease = Mock(
        user_id=uuid4(),
        key=vault.FAVORITES_ARTIST,
        payload=payload,
        checkpoint={"candidates": [blocked, original]},
    )
    context = Mock()
    handler(context, lease)
    search.assert_not_called()
    acquire.assert_called_once_with(original, context, supplemental=True)
    lease.key = vault.PLAYLIST_ARTIST
    payload["playlist"] = str(uuid4())
    handler(context, lease)
    assert acquire.call_count == 3
    assert acquire.call_args_list[1].args[0] == blocked
