"""Run the two shipped Room sampling queries against the exported SQLite schema."""

import json
import re
import sqlite3
from pathlib import Path

import pytest

ANDROID = Path(__file__).resolve().parents[2] / "apps/android"
LOCAL = ANDROID / "src/main/kotlin/app/autplay/data/local"
DAO = (LOCAL / "dao/Daos.kt").read_text(encoding="utf-8")


def query(method):
    """Expand the actual constants in the @Query immediately preceding this method."""
    signature = f"suspend fun {method}("
    assert DAO.count(signature) == 1, method
    expression = DAO.split(signature)[0].rsplit("@Query(", 1)[1].strip()
    assert expression.endswith(")"), method
    expression = expression[:-1].strip().removesuffix(",")
    parts = []
    pieces = expression.split('"""')
    assert len(pieces) >= 3 and len(pieces) % 2 == 1, method
    for index, piece in enumerate(pieces):
        if index % 2:
            parts.append(piece)
            continue
        token = piece.strip().strip("+").strip()
        if not token:
            continue
        assert token in {"LIBRARY_MEMBERSHIP", "WAVE_ALLOWED"}, token
        declaration = f'const val {token} = """'
        assert DAO.count(declaration) == 1, token
        parts.append(DAO.split(declaration)[1].split('"""', 1)[0])
    return "".join(parts)


PLAYBACK = query("playbackCandidates")
COLLECTION = query("collectionWaveCandidates")


@pytest.fixture
def db():
    source = (LOCAL / "AutPlayDatabase.kt").read_text(encoding="utf-8")
    (version,) = re.findall(r"^\s*version = (\d+),", source, re.M)
    path = ANDROID / "schemas/app.autplay.data.local.AutPlayDatabase" / f"{version}.json"
    schema = json.loads(path.read_bytes())["database"]
    assert schema["version"] == int(version)
    connection = sqlite3.connect(":memory:")
    try:
        connection.execute("PRAGMA foreign_keys = ON")
        for table in schema["entities"]:
            for definition in (table, *table.get("indices", [])):
                sql = definition["createSql"].replace("${TABLE_NAME}", table["tableName"])
                connection.execute(sql)
        yield connection
        assert not list(connection.execute("PRAGMA foreign_key_check"))
    finally:
        connection.close()


def track(db, name, owner="owner", *, vault=False, removed=None, deleted=None, saved=True):
    db.execute(
        """INSERT INTO user_track_ref (
            local_user_track_ref_id, server_profile_id, deleted_at_ms, server_user_track_ref_id,
            server_recording_id, resolution_status, sync_state, last_local_sequence,
            created_at_ms, updated_at_ms)
            VALUES (?, ?, ?, ?, ?, ?, 'CLEAN', 0, 1, 1)""",
        (
            name,
            owner,
            deleted,
            name if vault else None,
            name if vault else None,
            "RESOLVED" if vault else "UNRESOLVED",
        ),
    )
    if saved:
        db.execute(
            """INSERT INTO library_entry (
                local_library_entry_id, local_user_track_ref_id, server_profile_id, removed_at_ms,
                source, availability_status, sync_state, added_at_ms, updated_at_ms,
                last_local_sequence)
                VALUES (?, ?, ?, ?, 'IMPORT', ?, 'CLEAN', 1, 1, 0)""",
            (name, name, owner, removed, "VAULT" if vault else "LOCAL"),
        )


def preference(db, name, state, *, excluded=False, owner="owner"):
    db.execute(
        """INSERT INTO user_track_preference (
            local_user_track_ref_id, preference, excluded_from_taste, server_profile_id,
            sync_state, last_local_sequence, updated_at_ms)
            VALUES (?, ?, ?, ?, 'CLEAN', 0, 1)""",
        (name, state, excluded, owner),
    )


def download(db, name, owner="owner", state="COMPLETED"):
    db.execute(
        """INSERT INTO download_intent (
            download_intent_id, local_user_track_ref_id, server_profile_id, state,
            desired_storage_class, quality_policy, source_policy, created_at_ms, updated_at_ms)
            VALUES (?, ?, ?, ?, 'DOWNLOAD', 'DEFAULT', 'VAULT', 1, 1)""",
        (name, name, owner, state),
    )


def sample(db, *, owner="owner", vault=False, limit=200, sql=PLAYBACK, **options):
    params = {
        "profileId": owner,
        "vaultAvailable": vault,
        "limit": limit,
        "randomOrder": True,
        "excludeSnapshot": None,
        "onlyArtist": None,
        "includeSyncedCatalog": False,
        "balanceArtists": False,
        "requireWaveAudio": False,
        "onlyTrackIds": None,
        "restrictTrackIds": False,
        "includePlaylist": False,
    }
    return [row[0] for row in db.execute(sql, params | options)]


@pytest.mark.parametrize("sql", [PLAYBACK, COLLECTION], ids=["playback", "collection"])
def test_offline_sources_require_readable_local_audio_or_completed_owned_download(db, sql):
    for name in (
        "saf",
        "media",
        "revoked",
        "missing",
        "download",
        "pending",
        "wrong-download",
        "vault",
        "metadata",
    ):
        track(db, name, vault=name == "vault")
    for name, status, granted, uri in [
        ("saf", "AVAILABLE", 1, "content://documents/song"),
        ("media", "AVAILABLE", 0, "content://media/external/audio/media/1"),
        ("revoked", "AVAILABLE", 0, "content://documents/revoked"),
        ("missing", "MISSING", 1, "content://documents/missing"),
    ]:
        db.execute(
            """INSERT INTO local_audio_state (
                local_audio_state_id, local_user_track_ref_id, status, persisted_uri_permission,
                content_uri, storage_class, created_at_ms, updated_at_ms)
                VALUES (?, ?, ?, ?, ?, 'USER_IMPORT', 1, 1)""",
            (name, name, status, granted, uri),
        )
    download(db, "download")
    download(db, "pending", state="PENDING")
    download(db, "wrong-download", owner="another")
    assert set(sample(db, sql=sql)) == {"saf", "media", "download"}
    assert set(sample(db, vault=True, sql=sql)) == {"saf", "media", "download", "vault"}


@pytest.mark.parametrize("sql", [PLAYBACK, COLLECTION], ids=["playback", "collection"])
def test_owner_removal_resolution_and_duplicate_library_entries_are_guarded(db, sql):
    track(db, "ready", vault=True)
    track(db, "other", owner="another", vault=True)
    track(db, "removed", vault=True, removed=1)
    track(db, "deleted", vault=True, deleted=1)
    track(db, "unresolved", vault=True)
    db.execute("""UPDATE user_track_ref SET resolution_status='UNRESOLVED'
                  WHERE local_user_track_ref_id='unresolved'""")
    # Room enforces one library row per reference. Multiple saves must still yield one row.
    with pytest.raises(sqlite3.IntegrityError, match=r"library_entry\.local_user_track_ref_id"):
        db.execute(
            "UPDATE library_entry SET local_user_track_ref_id='ready' "
            "WHERE local_library_entry_id='removed'"
        )
    preference(db, "ready", "LIKED")
    assert sample(db, vault=True, sql=sql) == ["ready"]
    track(db, "legacy", owner="legacy-unscoped")
    download(db, "legacy", owner=None)
    assert sample(db, owner="legacy-unscoped", sql=sql) == ["legacy"]


@pytest.mark.parametrize("sql", [PLAYBACK, COLLECTION], ids=["playback", "collection"])
def test_sampling_is_bounded_random_and_reaches_beyond_sorted_ui_window(db, sql):
    for number in range(5_200):
        track(db, f"track-{number}", vault=number >= 5_000)
    first, second = (sample(db, sql=sql, vault=True) for _ in range(2))
    assert len(first) == len(set(first)) == len(second) == 200
    assert first != second
    assert all(int(name.split("-")[1]) >= 5_000 for name in first + second)
    assert len(sample(db, sql=sql, vault=True, limit=1)) == 1


@pytest.mark.parametrize("sql", [PLAYBACK, COLLECTION], ids=["playback", "collection"])
def test_vetoes_apply_to_recording_aliases_only_within_the_profile(db, sql):
    for name in ("kept", "alias", "disliked", "excluded"):
        track(db, name, vault=True)
    track(db, "foreign", owner="other", vault=True)
    db.execute(
        "UPDATE user_track_ref SET server_recording_id='disliked' "
        "WHERE local_user_track_ref_id='alias'"
    )
    db.execute(
        "UPDATE user_track_ref SET server_recording_id='kept' "
        "WHERE local_user_track_ref_id='foreign'"
    )
    preference(db, "disliked", "DISLIKED")
    preference(db, "excluded", "LIKED", excluded=True)
    preference(db, "foreign", "DISLIKED", owner="other")
    assert sample(db, sql=sql, vault=True) == ["kept"]


def test_collection_reserves_local_starts_even_when_catalogue_is_large(db):
    for i in range(250):
        track(db, f"remote-{i}", vault=True)
    for i in range(8):
        name = f"local-{i}"
        track(db, name)
        download(db, name)
    rows = sample(db, sql=COLLECTION, vault=True)
    assert len(rows) == len(set(rows)) == 200
    assert set(rows[:8]) == {f"local-{i}" for i in range(8)}


def test_playlist_membership_and_independent_likes_use_the_owner_scope(db):
    for ref in ("liked", "manual", "auto", "deleted", "removed", "foreign"):
        track(db, ref, vault=True, saved=False)
    preference(db, "liked", "LIKED")
    for ref in ("manual", "auto", "deleted", "removed", "foreign"):
        profile = "other" if ref == "foreign" else "owner"
        db.execute(
            """INSERT INTO playlist (
                local_playlist_id, name, visibility, playlist_type, sync_state,
                last_local_sequence, created_at_ms, updated_at_ms, deleted_at_ms,
                server_profile_id, owner_named)
                VALUES (?, ?, 'PRIVATE', ?, 'CLEAN', 0, 1, 1, ?, ?, 1)""",
            (
                ref,
                ref,
                "SMART" if ref == "auto" else "MANUAL",
                2 if ref == "deleted" else None,
                profile,
            ),
        )
        db.execute(
            """INSERT INTO playlist_entry (
                local_playlist_entry_id, local_playlist_id, local_user_track_ref_id, position_key,
                added_at_ms, sync_state, last_local_sequence, server_profile_id, removed_at_ms)
                VALUES (?, ?, ?, '1', 1, 'CLEAN', 0, ?, ?)""",
            (ref, ref, ref, profile, 2 if ref == "removed" else None),
        )
    assert set(sample(db, vault=True, sql=COLLECTION)) == {"liked", "manual"}
    assert sample(db, vault=True) == []
    assert sample(db, vault=True, includePlaylist=True) == ["manual"]


@pytest.mark.parametrize("sql", [PLAYBACK, COLLECTION], ids=["playback", "collection"])
def test_tombstones_and_redirects_hide_only_the_affected_recording_and_profile(db, sql):
    for ref in ("kept", "hidden", "redirected"):
        track(db, ref, vault=True)
    db.executemany(
        """INSERT INTO tombstone (
            tombstone_id, server_profile_id, aggregate_type, aggregate_local_id,
            aggregate_server_id, deleted_by_event_id, deleted_at_ms, retain_until_ms, server_acked)
            VALUES (?, ?, 'RECORDING', ?, ?, 'event', 1, 2, 1)""",
        [("a", "owner", "hidden", "hidden"), ("b", "other", "kept", "kept")],
    )
    db.execute(
        """INSERT INTO aggregate_redirect (
            server_profile_id, aggregate_type, alias_local_id, alias_server_id, canonical_local_id,
            canonical_server_id, created_by_server_sequence, created_at_ms)
            VALUES ('owner', 'RECORDING', 'old', 'redirected', 'new', 'kept', 1, 1)"""
    )
    assert sample(db, sql=sql, vault=True) == ["kept"]
