from __future__ import annotations

import json
from uuid import uuid4

import pytest

from local_music_acquisition.source_metadata import (
    MAX_EVIDENCE_BYTES,
    bounded_source_metadata,
    confirmed_publication,
    native_metadata,
    yt_dlp_metadata,
)


@pytest.mark.parametrize(
    "provider,identifier",
    [("yt_dlp", "-123456789_"), ("yt_dlp", "_123456789-"), ("soundcloud", 123456)],
)
def test_publication_id_survives_without_tags_and_with_oversized_extras(provider, identifier):
    minimal = yt_dlp_metadata({"id": identifier}, provider=provider)
    assert minimal == {
        "schema_version": 1,
        "provider": "SOUNDCLOUD" if provider == "soundcloud" else "YOUTUBE",
        "source_id": str(identifier),
        "fields": {},
        "artwork": [],
        "external_ids": {},
    }
    host = "i1.sndcdn.com" if provider == "soundcloud" else "i.ytimg.com"
    result = yt_dlp_metadata(
        {
            "id": identifier,
            "artist": "Performer",
            "track": "Song",
            "album": "界" * 500,
            "album_artist": "界" * 500,
            "composer": "界" * 500,
            "genres": ["界" * 99 + str(n) for n in range(10)],
            "thumbnails": [{"url": f"https://{host}/" + "界" * 930}] * 4,
        },
        provider=provider,
    )
    assert result["source_id"] == str(identifier)
    assert result["fields"]["title"] == "Song"
    assert result["artwork"] == []
    assert bounded_source_metadata(result, provider=provider) == result
    assert len(json.dumps(result, ensure_ascii=False).encode()) <= MAX_EVIDENCE_BYTES


@pytest.mark.parametrize(
    "provider,invalid",
    [
        ("yt_dlp", "short"),
        ("yt_dlp", 12345678901),
        ("yt_dlp", "abcde/ghijk"),
        ("soundcloud", True),
        ("soundcloud", "00001"),
        ("soundcloud", "12345678901234567890"),
        ("soundcloud", "artist/track"),
    ],
)
def test_invalid_publication_ids_cannot_be_recovered_from_other_fields(provider, invalid):
    info = {"id": invalid, "track": "Artist - Song", "display_id": "12345678901"}
    assert yt_dlp_metadata(info, provider=provider) is None
    assert not confirmed_publication(provider, invalid, info)


@pytest.mark.parametrize(
    "provider,identifier,extractor",
    [("yt_dlp", "-123456789_", "Youtube"), ("soundcloud", 123, "Soundcloud")],
)
def test_final_identity_requires_matching_id_and_extractor(provider, identifier, extractor):
    result = {"id": str(identifier), "extractor_key": extractor}
    assert confirmed_publication(provider, identifier, result)
    assert not confirmed_publication(provider, identifier, result | {"ie_key": "Generic"})
    assert not confirmed_publication(provider, identifier, result | {"id": "98765432109"})
    assert not confirmed_publication(provider, identifier, {"display_id": identifier})


@pytest.mark.parametrize(
    ("tagged", "publication", "expected"),
    [
        ("Song", "Artist - Song (Explicit)", "Song (Explicit)"),
        ("Song", "Artist | Song [Clean] (Official Audio)", "Song (Clean)"),
        ("Song", "Artist - Song - Clean Version", "Song (Clean)"),
        ("Song (Clean)", "Artist - Song (Explicit)", None),
        ("Song (Clean)", "Artist - Another Song (Explicit)", "Song (Clean)"),
        ("Song?", "Artist - Song! (Explicit)", "Song?"),
        ("Song (Live)", "Artist - Song (Explicit)", "Song (Live)"),
        ("Clean", "Artist - Clean", "Clean"),
        ("Song", "Artist - Song (Explicit]", "Song"),
        (None, "Artist - Song (Explicit)", None),
    ],
)
def test_publication_lyric_edition_respects_the_music_tag(
    tagged: str | None, publication: str, expected: str | None
) -> None:
    native = yt_dlp_metadata(
        {"id": "abcdefghijk", "track": tagged, "title": publication, "artists": ["Artist"]},
        provider="yt_dlp",
    )
    assert native is not None
    expected_fields = {"artist": "Artist"}
    if expected is not None:
        expected_fields["title"] = expected
    assert native["fields"] == expected_fields


def test_explicit_recording_tags_keep_versions_and_real_release_precision() -> None:
    recording = str(uuid4())
    result = yt_dlp_metadata(
        {
            "id": "abcdefghijk",
            "track": "Песня (Live)",
            "artist": "Artist, Guest",
            "album": "Album",
            "album_artist": "Album Artist",
            "release_year": 2021,
            "upload_date": "20241001",
            "uploader": "Uploader",
            "series": "Series",
            "mb_recording_id": recording,
            "track_number": 2,
            "disc_number": 1,
            "isrc": "USABC2100001",
            "genres": ["Jazz", "Jazz"],
        },
        provider="yt_dlp",
    )
    assert result is not None
    assert result["provider"] == "YOUTUBE"
    assert result["fields"] == {
        "title": "Песня (Live)",
        "artist": "Artist, Guest",
        "album": "Album",
        "album_artist": "Album Artist",
        "release_date": "2021",
        "track_number": 2,
        "disc_number": 1,
        "mb_recording_id": recording,
        "genres": ["Jazz"],
    }
    assert result["external_ids"] == {"isrc": "USABC2100001"}
    assert "Uploader" not in json.dumps(result)


def test_uploader_video_title_series_and_upload_date_are_not_music_tags() -> None:
    result = yt_dlp_metadata(
        {
            "id": "abcdefghijk",
            "title": "Artist - Song",
            "uploader": "Artist",
            "series": "Album",
            "upload_date": "20260101",
        },
        provider="yt_dlp",
    )
    assert result is not None
    assert result["fields"] == {}
    assert set(result) == {
        "schema_version",
        "provider",
        "source_id",
        "fields",
        "external_ids",
        "artwork",
    }


@pytest.mark.parametrize(
    "value,expected",
    [("20210102", "2021-01-02"), ("2021-02", "2021-02"), ("20210230", None), ("2021-00-00", None)],
)
def test_dates_are_validated_without_manufacturing_a_day(value: str, expected: str | None) -> None:
    result = yt_dlp_metadata({"id": "1", "release_date": value}, provider="bandcamp")
    assert result is not None
    assert result["fields"].get("release_date") == expected  # type: ignore[union-attr]


def test_release_timestamp_is_explicit_and_publication_timestamp_ignored() -> None:
    result = yt_dlp_metadata(
        {"id": "1", "release_timestamp": 1396483200, "timestamp": 1704067200},
        provider="bandcamp",
    )
    assert result is not None
    assert result["fields"] == {"release_date": "2014-04-03"}


def test_soundcloud_avatar_fallback_never_becomes_album_art() -> None:
    result = yt_dlp_metadata(
        {
            "id": "1",
            "album": "Album",
            "thumbnails": [{"url": "https://i1.sndcdn.com/avatars-fixture-large.jpg"}],
        },
        provider="soundcloud",
    )
    assert result is not None
    assert result["artwork"] == [
        {
            "kind": "thumbnail",
            "source_id": "1",
            "url": "https://i1.sndcdn.com/avatars-fixture-large.jpg",
        }
    ]


@pytest.mark.parametrize(
    "url",
    [
        "http://i1.sndcdn.com/art.jpg",
        "https://127.0.0.1/art.jpg",
        "https://i1.sndcdn.com.evil.test/art.jpg",
        "https://user:secret@i1.sndcdn.com/art.jpg",
        "https://i1.sndcdn.com/art.jpg?token=secret",
        "https://i1.sndcdn.com:443/art.jpg",
        "https://i1.sndcdn.com/art.jpg#secret",
        "file:///private/art.jpg",
    ],
)
def test_invalid_optional_artwork_keeps_valid_fields(url: str) -> None:
    result = native_metadata(
        "soundcloud",
        "1",
        {"title": "Song", "release_date": "bad"},
        artwork=[{"kind": "album", "url": url, "source_id": "1"}],
    )
    assert result is not None
    assert result["fields"] == {"title": "Song"}
    assert result["artwork"] == []
    assert "secret" not in json.dumps(result)


def test_bounded_fields_ids_and_four_artwork_hints() -> None:
    result = native_metadata(
        "jamendo",
        "1",
        {
            "title": "Song",
            "album": "x" * 501,
            "track_number": True,
            "mb_release_id": "not-uuid",
            "genres": ["Jazz"],
        },
        native_album_id="123",
        native_artist_id="456",
        artwork=[
            {
                "kind": "album",
                "source_id": "album:123",
                "url": "https://usercontent.jamendo.com?type=album&id=123&width=600",
            }
        ]
        * 8,
    )
    assert result is not None
    assert result["fields"] == {"title": "Song", "genres": ["Jazz"]}
    assert result["external_ids"] == {"native_album_id": "123", "native_artist_id": "456"}
    assert len(result["artwork"]) == 4  # type: ignore[arg-type]
    assert len(json.dumps(result, ensure_ascii=False).encode()) <= MAX_EVIDENCE_BYTES
    assert bounded_source_metadata(result, provider="bandcamp") is None


def test_too_large_evidence_is_omitted_not_truncated_into_a_false_identity() -> None:
    result = native_metadata(
        "jamendo",
        "1",
        {key: "界" * 500 for key in ("title", "artist", "album", "album_artist")}
        | {"genres": ["界" * 99 + str(n) for n in range(10)]},
        artwork=[
            {
                "kind": "album",
                "source_id": "1",
                "url": "https://usercontent.jamendo.com/" + "界" * 900,
            }
        ]
        * 4,
    )
    assert result is None


@pytest.mark.parametrize("source_id", [None, True, "https://private.test/path", "id?token=secret"])
def test_invalid_native_identity_is_omitted(source_id: object) -> None:
    assert native_metadata("jamendo", source_id, {"title": "Song"}) is None


def test_bandcamp_track_cover_requires_page_art_identity():
    from local_music_acquisition.source_metadata import yt_dlp_metadata

    record = {
        "id": "9",
        "artist": "Artist",
        "track": "Song",
        "thumbnail": "https://f4.bcbits.com/img/a123_5.jpg",
    }
    assert yt_dlp_metadata(record, provider="bandcamp")["artwork"][0]["kind"] == "thumbnail"
    assert (
        yt_dlp_metadata(dict(record, native_art_id=123), provider="bandcamp")["artwork"][0]["kind"]
        == "track"
    )
