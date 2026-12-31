from autplay.domain.artist_credits import provisional_collaboration
from autplay.domain.track_metadata import lookup_title
from autplay.domain.track_names import project_names, search_label, strip_title_notices, track_names


def test_explicit_collaboration_separator_preserves_individual_stage_names() -> None:
    assert provisional_collaboration("Apashe X Tha Trickaz") == ("Apashe", "Tha Trickaz")
    assert provisional_collaboration("Joji \u00d7 Ryanjacob") == ("Joji", "Ryanjacob")
    for solo in ("Allie X", "Asper X", "Zeus X Crona", "Earth, Wind & Fire"):
        assert provisional_collaboration(solo) == ()


def test_filename_suffix_needs_independent_evidence() -> None:
    raw = "The_Winery_Dogs_-_The_Dying_64218614.mp3"
    assert track_names(raw, None) == ("The Dying 64218614", "The Winery Dogs")
    assert track_names(raw, None, source_id="64218614") == ("The Dying", "The Winery Dogs")
    assert track_names("AC_DC_-_1984.mp3", "AC/DC") == ("AC DC - 1984", "AC/DC")
    assert track_names("Hush_(Live).flac", "Muse/Ellie Goulding") == (
        "Hush (Live)",
        "Muse/Ellie Goulding",
    )


def test_filename_recognizes_mixed_case_placeholders_only_with_clear_evidence() -> None:
    for placeholder in ("UNKNOWN ARTIST", "unknown artist", "<Unknown>"):
        assert track_names("AC/DC - Song.mp3", placeholder) == ("Song", "AC/DC")
        assert track_names("AC/DC - Song", placeholder) == ("AC/DC - Song", placeholder)
        assert track_names("A - B - Song.flac", placeholder) == ("A - B - Song", placeholder)
    assert track_names("AC/DC - Song.mp3", "Unknown Artists") == (
        "AC/DC - Song",
        "Unknown Artists",
    )


def test_projected_placeholder_keeps_original_evidence_and_respects_locked_fields() -> None:
    raw = "Artist - Song.mp3"
    for source in ("EMBEDDED", "SOURCE_NATIVE", "USER", "MUSICBRAINZ"):
        proof = {"source": source, "source_id": "file"}
        doc = {"fields": {"artist": "Unknown Artist"}, "provenance": {"artist": proof}}
        result = project_names(doc, raw, None)
        if source in {"EMBEDDED", "SOURCE_NATIVE"}:
            assert result["fields"] == {"artist": "Artist", "title": "Song"}
            assert result["provenance"]["artist"]["source"] == "FILENAME"
            assert result["name_originals_v1"]["artist"]["value"] == "Unknown Artist"
        else:
            assert result["fields"] == {"artist": "Unknown Artist", "title": "Artist - Song"}
        assert project_names(result, raw, None) is result


def test_title_guest_alias_is_resolved_once_before_removing_repeated_performers() -> None:
    from autplay.domain.artist_credits import recording_credit

    stage = "Публика Выбирает Сама"
    alias = "Е. Алехин"  # noqa: RUF001
    raw = f"Song (feat. {alias})"
    for lead, expected in ((stage, stage), ("AC/DC", f"AC/DC feat. {stage}")):
        result = track_names(raw, lead)
        assert result == ("Song", expected)
        assert track_names(*result) == result
        projected = project_names({}, raw, lead)
        assert projected["fields"]["title"] == "Song"
        assert projected["fields"].get("artist", lead) == expected
        assert project_names(projected, raw, lead) is projected
    assert track_names("Song (ft. 25-17)", "25/17") == ("Song", "25/17")
    assert track_names("Song (ft. 25-17 & AC/DC)", "Lead") == ("Song", "Lead feat. 25/17 & AC/DC")

    # An explicit credit with two IDs outranks the alias spelling.
    duet = recording_credit(
        [
            {"mbid": "1", "name": stage, "credited_name": stage, "join_phrase": " feat. "},
            {"mbid": "2", "name": alias, "credited_name": alias, "join_phrase": ""},
        ]
    )
    assert duet and duet.preferred == f"{stage} feat. {alias}"
    assert track_names(raw, duet.credited, catalog=duet) == ("Song", duet.credited)


def test_unstructured_title_guests_extend_only_a_balanced_trailing_guest_list() -> None:
    for old, expected in (
        ("Lead (feat. A)", "Lead (feat. A, B)"),
        ("Lead [FT. A]", "Lead [FT. A, B]"),
        ("Lead (featuring AC/DC)", "Lead (featuring AC/DC, B)"),
        ("Lead feat. A (Live)", "Lead feat. A (Live), B"),
        ("Lead (feat. A]", "Lead (feat. A], B"),
        ("Lead (Live)", "Lead (Live) feat. B"),
    ):
        raw = "Song feat. B"
        assert track_names(raw, old) == ("Song", expected)
        projected = project_names({}, raw, old)
        assert projected["fields"] == {"title": "Song", "artist": expected}
        assert project_names(projected, raw, old) is projected
    assert track_names("Song feat. A & B", "Lead [ft. A]") == ("Song", "Lead [ft. A, B]")
    assert track_names("Song feat. A", "Lead (feat. A)") == ("Song", "Lead (feat. A)")
    locked = {
        "fields": {"artist": "Lead (feat. A)"},
        "provenance": {"artist": {"source": "USER", "locked": True}},
    }
    assert project_names(locked, "Song feat. B", "Lead") is locked


def test_existing_guest_alias_matches_the_title_before_adding_any_new_guest() -> None:
    alias = "Е. Алехин"  # noqa: RUF001
    stage = "Публика Выбирает Сама"
    raw = f"Song (feat. {alias})"
    for label in (
        "Lead [FT. {}]",
        "Lead (feat. A, {})",
        "Lead (featuring AC/DC & {})",
        "Lead ft. A; {}",
        "Lead [feat. {} x A]",
        "Lead feat. A \u00d7 {}",
        "Lead feat. A ft. {}",
        "Earth, Wind & Fire (feat. {})",
    ):
        artist = label.format(alias)
        expected = label.format(stage)
        assert track_names(raw, artist) == ("Song", expected)
        assert track_names(f"Song ft. {stage}", artist) == ("Song", expected)
        projected = project_names({}, raw, artist)
        assert projected["fields"] == {"artist": expected, "title": "Song"}
        assert project_names(projected, raw, artist) is projected
    assert track_names(f"Song feat. {alias} & B", f"Lead [FT. {alias}]") == (
        "Song",
        f"Lead [FT. {stage}, B]",
    )


def test_confirmed_whole_names_and_unmarked_or_malformed_labels_remain_intact() -> None:
    from autplay.domain.artist_credits import recording_credit

    alias = "Е. Алехин"  # noqa: RUF001
    for literal in (
        f"Lead [FT. {alias})",
        f"Lead (feat. {alias}]",
        f"Lead [FT. A, {alias}",
        f"Lead, {alias}",
        f"Lead & {alias}",
        f"Lead/{alias}",
        "Lead [FT. AC/DC]",
    ):
        assert track_names("Song", literal) == ("Song", literal)

    for name in (f"Lead [FT. {alias}]", f"Lead (feat. A, {alias})"):
        linked = recording_credit(
            [{"mbid": "1", "name": name, "credited_name": name, "join_phrase": ""}]
        )
        assert linked is not None
        assert track_names("Song", name, catalog=linked) == ("Song", name)
        assert project_names({}, "Song", name, catalog=linked) == {}
        for source in ("USER", "MUSICBRAINZ"):
            doc = {
                "fields": {"artist": name},
                "provenance": {"artist": {"source": source, "source_id": "id"}},
            }
            assert project_names(doc, "Song", name) is doc


def test_display_style_and_search_equivalence() -> None:
    assert track_names("CAN’T GET OVER YOU", "Joji") == ("CAN’T GET OVER YOU", "Joji")  # noqa: RUF001
    assert search_label(" CAN’T　GET OVER YOU ") == search_label("can't get over you")  # noqa: RUF001
    assert search_label("25—17") == search_label("25/17")


def test_source_sites_are_removed_from_files_and_credits() -> None:
    assert track_names("[muzmo.ru] молчи speed up - Mp3on.net.mp3", "кис-кис | hitmos") == (
        "молчи (Sped Up)",
        "кис-кис",
    )
    assert track_names("Artist - [MUZMO.RU] - Title | www.lightaudio.ru", "Artist") == (
        "Title",
        "Artist",
    )
    assert track_names("Track (Live) (zaycev.net)", "https://hitmos.ru/ AC/DC") == (
        "Track (Live)",
        "AC/DC",
    )
    for literal in ("Hitmosaic", "my.muzmo.ru", "Band.fm", "AC/DC", "The Speed of Sound"):
        assert track_names(literal, literal) == (literal, literal)


def test_site_only_labels_stay_empty_until_real_evidence_arrives() -> None:
    proof = {"source": "EMBEDDED", "source_id": "file", "normalization_version": "display-v7"}
    doc = {"fields": {"artist": "[muzmo.ru] hitmos"}, "provenance": {"artist": proof}}
    clean = project_names(doc, "Track", None)
    assert clean["fields"]["artist"] is None
    assert clean["name_originals_v1"]["artist"]["value"] == "[muzmo.ru] hitmos"
    assert project_names(clean, "Track", None) is clean
    for site in ("[muzmo.ru]", "hitmos.mp3"):
        result = project_names({}, site, "hitmos")
        assert result["fields"] == {"title": None, "artist": None}
        assert project_names(result, site, "hitmos") is result
        assert project_names(result, "Song", "Artist")["fields"] == {
            "title": "Song",
            "artist": "Artist",
        }
    for source in ("USER", "MUSICBRAINZ"):
        protected = {"fields": doc["fields"], "provenance": {"artist": {**proof, "source": source}}}
        assert project_names(protected, "Track", None) is protected


def test_backfill_keeps_locked_names_explicit_clears_and_originals() -> None:
    doc = {
        "fields": {"title": "  My mix ", "artist": None},
        "provenance": {"title": {"source": "USER", "locked": True}},
    }
    assert project_names(doc, "Artist_-_Track.mp3", "Artist") is doc
    raw = "Artist_-_Track.mp3"
    clean = project_names({}, raw, None)
    assert clean["fields"] == {"title": "Track", "artist": "Artist"}
    assert not clean["name_originals_v1"]["artist"]["present"]
    assert clean["provenance"]["title"]["source"] == "FILENAME"
    assert project_names(clean, raw, None) is clean


def test_only_matching_confirmed_identity_replaces_an_embedded_name() -> None:
    fields = {"mb_recording_id": "rec", "mb_release_id": "edition", "title": "Hush (Live)"}
    proof = {"source": "EMBEDDED", "source_id": "audio", "locked": False, "observed_at": "t"}
    doc = {
        "fields": {**fields, "title": "Hush"},
        "provenance": {"title": proof},
        "catalog_identity_v1": {"fields": fields},
    }
    clean = project_names(doc, "Hush", None)
    assert clean["fields"]["title"] == "Hush (Live)"
    assert clean["name_originals_v1"]["title"]["value"] == "Hush"
    assert project_names(clean, "Hush", None) is clean
    stale = {**doc, "catalog_identity_v1": {"fields": {**fields, "mb_release_id": "other"}}}
    assert project_names(stale, "Hush", None) is stale


def test_provisional_titles_can_be_cleaned_without_an_audio_extension() -> None:
    raw = "рай_открыт_для_всех_Е_Алехин_публика_выбирает_сама"  # noqa: RUF001
    assert track_names(raw, "Публика Выбирает Сама") == (
        "рай открыт для всех",
        "Публика Выбирает Сама",
    )
    assert track_names("2WEI - Catapult", "2WEI") == ("Catapult", "2WEI")
    assert track_names("Outlaw | Official Video", "Intelligency")[0] == "Outlaw"
    assert track_names("Go_A - SHUM (Official Lyric Video - Single Edit)", "Go_A") == (
        "SHUM (Single Edit)",
        "Go_A",
    )
    assert track_names("Song | Official Music Video (Prod. X)", None)[0] == "Song (Prod. X)"
    assert track_names("Orbit (Official Music Video Remastered)", None)[0] == "Orbit (Remastered)"
    assert track_names("Down (Nurko Remix /Official Audio)", None)[0] == "Down (Nurko Remix)"
    assert track_names("Sugar | Official Video 2022 |", None)[0] == "Sugar (2022)"
    for literal in ("AC/DC", "artifact_001", "I AM ___", "Live @DOM_2011", "Official Video"):
        assert track_names(literal, None)[0] == literal
    assert track_names("Singer - Song", "Different singer")[0] == "Singer - Song"


def test_premiere_notice_is_removed_from_source_titles_and_lookup() -> None:
    for raw, title in (
        ("Song [" + "официальная премьера трека".upper() + "!] (Acoustic)", "Song (Acoustic)"),
        ("Song (Live) — официальная премьера трека", "Song (Live)"),
        ("Song официальная премьера трека!", "Song"),
        ("Официальная премьера трека", "Официальная премьера трека"),
    ):
        assert track_names(raw, None)[0] == title
        assert lookup_title(raw) == title
    assert track_names("Artist - Song (официальная премьера трека).mp3", None) == (
        "Song",
        "Artist",
    )


def test_publication_and_promotion_notices_are_removed_from_source_titles_and_lookup() -> None:
    premieres = (
        "Премьера трека",
        "Премьера песни",
        "Премьера сингла",
        "Премьера клипа",
        "Официальная премьера",
        "Official Track Premiere",
    )
    other_notices = (
        "Официальное аудио",
        "Официальный видеоклип",
        "Лирик-видео",
        "Текст песни",
        "Видео с текстом",  # noqa: RUF001
        "Новый трек",
        "Новая песня",
        "Новинка 2026",
        "New Song",
        "Официальный клип",
        "Official Music Video",
        "Official Audio",
    )
    cases = [
        (raw, "Song (Live)")
        for notice in premieres + other_notices
        for raw in (f"Song [{notice}] (Live)", f"Song (Live) — {notice}")
    ]
    cases.extend((f"Song {notice}", "Song") for notice in premieres)
    cases.append(("Song — Новый трек | Official Track Premiere (Live)", "Song (Live)"))
    cases.extend(
        (title, title)
        for title in (
            "Премьера",
            "Официальная премьера трека - Song",
            "Очень новая песня",
            "Я пишу текст песни",
            "Song (Remix 2026)",
        )
    )
    for raw, title in cases:
        assert track_names(raw, None)[0] == title
        assert lookup_title(raw) == title


def test_audited_publication_notices_are_cleaned_for_lookup_and_display() -> None:
    cases = (
        ("Курорт (Премьера клипа, 2020)", "Курорт"),
        ("Мен таулума | Премьера трека 2026", "Мен таулума"),
        ("Выпуская дым | 2019 Премьера", "Выпуская дым"),
        ("Привет, родня (Премьера трека 2023!!)", "Привет, родня"),
        ("Лететь как птица (Премьера)", "Лететь как птица"),
        ("Suffer (Music Video)", "Suffer"),
        ("Fighter (Official HD Video)", "Fighter"),
        ("Sapés comme jamais (Clip officiel)", "Sapés comme jamais"),
        ("Chichinya (Official Visualiser)", "Chichinya"),
        ("Bailar Contigo (Video Oficial)", "Bailar Contigo"),
        ("We Are The Hearts (Lyrics) [CC]", "We Are The Hearts"),
        ("Моё молчание (Lyric video 2024)", "Моё молчание"),
        ("Firefly [NCS Release]", "Firefly"),
        ("Firework (OUT NOW)", "Firework"),
        ("Smile (Calvin Logue Edit) [FREE DOWNLOAD]", "Smile (Calvin Logue Edit)"),
    )
    for raw, title in cases:
        assert track_names(raw, None)[0] == title
        assert strip_title_notices(raw) == title
    assert track_names("Artist - Video", "Artist") == ("Video", "Artist")
    assert track_names("Artist - Video.flac", "Artist") == ("Video", "Artist")
    assert lookup_title("Курорт (Премьера клипа, 2020) (Live)") == "Курорт (Live)"


def test_display_cleans_versions_and_excerpts_without_losing_download_evidence() -> None:
    cases = (
        ("Song (Original Mix / Visualizer) [Preview]", "Song"),
        ("Zombie (No Need To Argue - Full Album)", "Zombie"),
        ("Прочь от всех (альбом «Прочь от всех», 2016)", "Прочь от всех"),
        ("Song (Album Version (Explicit)) - Song with Lyrics", "Song"),
        ("Снег (Live Music Video 2023) | Official Snippet", "Снег"),
        ("Song [Full HD Remastered] (Single 2026)", "Song"),
        ("Song (Official Epic Cover) [Teaser]", "Song"),
        ("Song (Video Edit) [Full Album]", "Song"),
        ("Smile (Calvin Logue Edit) [FREE DOWNLOAD]", "Smile"),
        ("Премьера", "Премьера"),
        ("Preview", "Preview"),
        ("Live and Let Die", "Live and Let Die"),
        ("Song [Subtitled] (Live)", "Song [Subtitled]"),
    )
    for raw, title in cases:
        assert strip_title_notices(raw, display_only=True) == title
        assert strip_title_notices(title, display_only=True) == title

    raw = "Курорт (Премьера трека, 2020) (Live) [Official Snippet]"
    proof = {"source": "SOURCE_NATIVE", "source_id": "download", "locked": False}
    current = {"fields": {"title": raw}, "provenance": {"title": proof}}
    projected = project_names(current, "01.mp3", "Artist")
    stored = projected["fields"]["title"]
    assert stored == "Курорт (Live) [Official Snippet]"
    assert strip_title_notices(stored, display_only=True) == "Курорт"
    assert projected["name_originals_v1"]["title"]["value"] == raw
    assert lookup_title(stored) == stored


def test_source_cleanup_is_repeatable_and_respects_manual_and_catalog_titles() -> None:
    raw = "Band_-_Some_Track"
    weak = project_names({}, raw, "Band")
    assert weak["fields"]["title"] == "Some Track"
    assert weak["provenance"]["title"]["source"] == "SOURCE_LABEL"
    assert project_names(weak, raw, "Band") is weak
    for source in ("USER", "MUSICBRAINZ"):
        protected = {"fields": {"title": raw}, "provenance": {"title": {"source": source}}}
        assert project_names(protected, raw, "Band") is protected


def test_stage_names_work_for_artists_outside_the_curated_table() -> None:
    from autplay.domain.artist_credits import recording_credit

    member = {
        "mbid": "artist-1",
        "name": "Silver Echo",
        "credited_name": "Lina Ray",
        "join_phrase": "",
    }
    project = recording_credit([member])
    assert project and project.preferred == "Lina Ray"
    linked = recording_credit([{**member, "legal_name": "Lina Ray"}])
    raw = "Evening_song_Lina_Ray_Silver_Echo"
    assert track_names(raw, "Lina Ray", catalog=linked) == ("Evening song", "Silver Echo")
    assert track_names(raw, "Silver Echo (real name: Lina Ray)") == ("Evening song", "Silver Echo")
    assert track_names("Evening_song_Silver_Echo", "Silver Echo") == (
        "Evening song Silver Echo",
        "Silver Echo",
    )
    assert track_names("A song about Silver Echo", "Silver Echo")[0] == "A song about Silver Echo"
    doc = project_names({}, raw, "Lina Ray", linked)
    assert doc["fields"] == {"artist": "Silver Echo", "title": "Evening song"}
    assert project_names(doc, raw, "Lina Ray", linked) is doc
    embedded = {
        "fields": {"artist": "Lina Ray (stage name: Silver Echo)"},
        "provenance": {"artist": {"source": "EMBEDDED", "source_id": "file"}},
    }
    normalized = project_names(embedded, raw, None)
    assert normalized["fields"] == {"artist": "Silver Echo", "title": "Evening song"}
    assert project_names(normalized, raw, None) is normalized
    guest = {"mbid": "artist-2", "name": "Lina Ray", "credited_name": "Lina Ray", "join_phrase": ""}
    duet = recording_credit(
        [{**member, "credited_name": "Silver Echo", "join_phrase": " feat. "}, guest]
    )
    assert duet and duet.preferred == "Silver Echo feat. Lina Ray"
    assert track_names("Duet", duet.credited, catalog=duet) == (
        "Duet",
        "Silver Echo feat. Lina Ray",
    )
    repeated = recording_credit(
        [{**member, "join_phrase": " / "}, {**member, "credited_name": "Silver Echo"}]
    )
    assert repeated and repeated.preferred == "Silver Echo"


def test_title_boundaries_preserve_guest_cover_and_remixer_credits() -> None:
    assert track_names("Письмо_для_Мая.mp3", "Мая") == ("Письмо для Мая", "Мая")
    credit = "Север (настоящее имя Иван Л.) feat. Мая"
    assert track_names("Cold ft. HS87", credit) == ("Cold", "Север feat. Мая, HS87")
    assert (
        track_names("Cold", "Север (настоящее имя Иван Л.) (feat. Мая)")[1] == "Север (feat. Мая)"
    )
    assert track_names("The_End_ft._RO", "RO") == ("The End", "RO")
    assert track_names("Mercy (LoSt. Remix)", "LoSt.")[0] == "Mercy (LoSt. Remix)"
    assert (
        track_names("Song (Original Artist cover)", "Cover Band")[0]
        == "Song (Original Artist cover)"
    )
    assert track_names("Quiet_song_-_AC/DC", "AC/DC") == ("Quiet song", "AC/DC")
    assert track_names("Cold", "Earth, Wind & Fire") == ("Cold", "Earth, Wind & Fire")
    assert track_names("Cover", "Group / Soloist")[1] == "Group / Soloist"
    doc = {"fields": {"composer": "Real Name"}}
    assert project_names(doc, "Piece", "Project Name") is doc


def test_featured_guests_are_projected_together_and_survive_reprojection() -> None:
    raw, primary = "Рядом быть feat. Хелависа&#x20;", "После 11"
    expected = {"title": "Рядом быть", "artist": "После 11 feat. Хелависа"}
    proof = {"source": "EMBEDDED", "source_id": "tags", "normalization_version": "display-v8"}
    artist_tag = {"fields": {"artist": primary}, "provenance": {"artist": proof}}
    before = project_names(artist_tag, raw, primary)
    replaced = project_names(before, "Другая песня feat. Другой гость", primary)
    assert replaced["fields"] == {"title": "Другая песня", "artist": "После 11 feat. Другой гость"}
    for initial, raw_title in (
        ({}, raw),
        ({"fields": {"title": raw}, "provenance": {"title": proof}}, "01.mp3"),
        (
            {
                "fields": {"title": raw, "artist": primary},
                "provenance": {"title": proof, "artist": proof},
            },
            raw,
        ),
    ):
        result = project_names(initial, raw_title, primary)
        assert result["fields"] == expected
        assert project_names(result, raw_title, primary) is result
    assert track_names("Song [Ft. A & B] (Live)", "Lead feat. A") == (
        "Song (Live)",
        "Lead feat. A, B",
    )
    assert track_names("Song featuring Guest", "Lead, Guest") == ("Song", "Lead, Guest")
    assert track_names("death bed | Feat. beabadoobee", "Powfu") == (
        "death bed",
        "Powfu feat. beabadoobee",
    )
    assert track_names("6 ft Under", "Singer") == ("6 ft Under", "Singer")
    assert track_names("[IKO NICE ft DJ BEN]", "NAITA") == ("IKO NICE", "NAITA feat. DJ BEN")
    assert track_names("[NAITA ft DJ BEN]", "NAITA") == ("[NAITA ft DJ BEN]", "NAITA")
    assert track_names("[IKO NICE ft DJ BEN]", None) == ("[IKO NICE ft DJ BEN]", None)
    assert track_names("Be Your Friend (Vigiland Feat. Alexander Tidebrink)", "Vigiland") == (
        "Be Your Friend",
        "Vigiland feat. Alexander Tidebrink",
    )
    assert track_names("Duet (Rock Remix feat. Tom)", "Singer") == (
        "Duet (Rock Remix)",
        "Singer feat. Tom",
    )
    assert track_names("Duet +feat. Tom #live", "Singer") == ("Duet #live", "Singer feat. Tom")
    assert track_names("Great feat of strength", "Lead") == ("Great feat of strength", "Lead")
    assert track_names("Song (Guest feat. B Remix)", "Lead") == (
        "Song (Guest feat. B Remix)",
        "Lead",
    )
    assert track_names(raw, None) == (raw, None)
    locked = {
        "fields": {"artist": "Chosen"},
        "provenance": {"artist": {"source": "USER", "locked": True}},
    }
    assert project_names(locked, raw, primary) is locked
