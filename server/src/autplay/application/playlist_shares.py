"""Capture the sender's ordered metadata independently of private library ownership."""

import hashlib
import json
from collections.abc import Sequence
from typing import Annotated, Any, Literal
from uuid import UUID, uuid4

from pydantic import BaseModel, ConfigDict, Field, model_validator
from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker


class SnapshotTrack(BaseModel):
    model_config = ConfigDict(extra="forbid")
    ref: UUID | None = None
    title: str | None = Field(default=None, max_length=2048)
    artist: str | None = Field(default=None, max_length=2048)
    duration_ms: int | None = Field(default=None, ge=0, le=2**63 - 1)


class SnapshotBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    playlist_id: UUID
    name: str = Field(min_length=1, max_length=120)
    description: str | None = Field(default=None, max_length=500)
    tracks: list[SnapshotTrack] = Field(max_length=10_000)
    entries: list[Annotated[int, Field(strict=True, ge=0)]] = Field(max_length=10_000)

    @model_validator(mode="after")
    def validate_entries(self) -> SnapshotBody:
        if not self.name.strip() or set(self.entries) != set(range(len(self.tracks))):
            raise ValueError("Invalid playlist name or track indices")
        if (
            len(self.name.encode("utf-16-le")) > 240
            or len((self.description or "").encode("utf-16-le")) > 1000
        ):
            raise ValueError("Playlist metadata exceeds the Android editor limit")
        fields = [self.name, self.description or ""]
        for track in self.tracks:
            fields.extend((track.title or "", track.artist or ""))
        if any("\x00" in field for field in fields):
            raise ValueError("Invalid metadata")
        sizes = [
            len((track.title or "").encode()) + len((track.artist or "").encode())
            for track in self.tracks
        ]
        if sum(sizes[index] for index in self.entries) > 4 * 1024 * 1024:
            raise ValueError("Playlist text exceeds the sharing limit")
        return self


class MusicShareEdition(BaseModel):
    model_config = ConfigDict(extra="forbid")
    source: Literal["musicbrainz", "discogs"]
    id: str = Field(min_length=1, max_length=36)

    @model_validator(mode="after")
    def validate_edition(self) -> MusicShareEdition:
        if self.source == "musicbrainz":
            if str(UUID(self.id)) != self.id:
                raise ValueError("Invalid MusicBrainz edition")
        elif not (
            self.id.isascii() and self.id.isdigit() and self.id[0] != "0" and len(self.id) <= 16
        ):
            raise ValueError("Invalid Discogs edition")
        return self


class MusicShareTrack(SnapshotTrack):
    title: str = Field(min_length=1, max_length=2048)
    disc: int | None = Field(default=None, ge=1, le=999)
    position: str | None = Field(default=None, max_length=32)
    recording_mbid: UUID | None = None


class MusicShareBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    kind: Literal["SINGLE", "ALBUM"]
    name: str = Field(min_length=1, max_length=500)
    artist: str | None = Field(default=None, max_length=500)
    edition: MusicShareEdition | None = None
    tracks: list[MusicShareTrack] = Field(min_length=1, max_length=5000)

    @model_validator(mode="after")
    def validate_tracklist(self) -> MusicShareBody:
        if self.kind == "SINGLE" and len(self.tracks) != 1:
            raise ValueError("A track share has exactly one track")
        fields = [self.name, self.artist or ""]
        for track in self.tracks:
            if not track.title.strip():
                raise ValueError("A track needs a title")
            fields.extend((track.title, track.artist or "", track.position or ""))
        if not self.name.strip() or any("\x00" in field for field in fields):
            raise ValueError("Invalid music metadata")
        return self


PLAYLIST_FORMAT = "autplay-playlist-v1"
MUSIC_SHARE_FORMAT = "autplay-music-share-v1"


class SnapshotTooLarge(ValueError):
    """The saved version exceeds the portable document limit."""


class PlaylistShares:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    def publish(self, owner: UUID, body: SnapshotBody) -> UUID:
        with self.sessions.begin() as session:
            document = {
                "format": PLAYLIST_FORMAT,
                "name": body.name,
                "description": body.description,
                "tracks": self._tracks(session, owner, body.tracks),
                "entries": body.entries,
            }
            return self._store(session, owner, body.playlist_id.bytes, body.tracks, document)

    def publish_music(self, owner: UUID, body: MusicShareBody) -> UUID:
        with self.sessions.begin() as session:
            tracks = self._tracks(session, owner, body.tracks)
            edition = body.edition.model_dump() if body.edition else None
            name, artist = body.name, body.artist
            if body.kind == "SINGLE":
                track = tracks[0]
                track.update(disc=1, position="1")
                if track["recording_id"]:
                    single = self._single_edition(session, track["recording_id"])
                    if single:
                        name, artist = single.title, single.artist
                        if single.mbid:
                            edition = {"source": "musicbrainz", "id": single.mbid}
            document = {
                "format": MUSIC_SHARE_FORMAT,
                "kind": body.kind,
                "name": name,
                "artist": artist,
                "edition": edition,
                "tracks": tracks,
            }
            return self._store(session, owner, b"music-share-v1", body.tracks, document)

    @staticmethod
    def _single_edition(session: Session, recording: str) -> Any:
        rows = session.execute(
            text("""
                SELECT release.title,credit.display_name AS artist,
                       (SELECT min(x.external_id)
                        FROM identity.external_reference x
                        JOIN identity.source_provider p USING(provider_id)
                        WHERE x.release_id=release.release_id AND x.deleted_at IS NULL
                          AND p.deleted_at IS NULL AND p.provider_key='musicbrainz'
                          AND x.external_entity_type='RELEASE'
                        HAVING count(DISTINCT x.external_id)=1) AS mbid
                FROM catalog.release_track t
                JOIN catalog.medium m USING(medium_id)
                JOIN catalog.release release USING(release_id)
                JOIN catalog.release_group g USING(release_group_id)
                JOIN catalog.artist_credit credit
                  ON credit.artist_credit_id=release.artist_credit_id
                WHERE t.recording_id=:recording AND g.primary_type='SINGLE'
                  AND t.deleted_at IS NULL AND m.deleted_at IS NULL
                  AND release.deleted_at IS NULL AND g.deleted_at IS NULL
                  AND m.track_count=1
                  AND NOT EXISTS (
                      SELECT FROM catalog.medium other
                      WHERE other.release_id=m.release_id AND other.medium_id<>m.medium_id
                        AND other.deleted_at IS NULL
                  )
                  AND NOT EXISTS (
                      SELECT FROM catalog.release_track other
                      WHERE other.medium_id=m.medium_id
                        AND other.release_track_id<>t.release_track_id
                        AND other.deleted_at IS NULL
                  )
                LIMIT 2
            """),
            {"recording": recording},
        ).all()
        return rows[0] if len(rows) == 1 else None

    @staticmethod
    def _tracks(
        session: Session, owner: UUID, source_tracks: Sequence[SnapshotTrack]
    ) -> list[dict[str, Any]]:
        refs = [track.ref for track in source_tracks if track.ref is not None]
        identities = (
            {
                ref: (str(recording) if recording else None, mbid)
                for ref, recording, mbid in session.execute(
                    text("""
                WITH owned AS (
                    SELECT u.user_track_ref_id, coalesce(u.recording_id, i.source_recording_id)
                        AS recording_id
                    FROM library.user_track_ref u
                    LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
                    WHERE u.user_id=:owner AND u.user_track_ref_id=ANY(CAST(:refs AS uuid[]))
                      AND u.deleted_at IS NULL
                ), candidates AS (
                    SELECT o.user_track_ref_id, x.external_reference_id
                    FROM owned o JOIN identity.external_reference x USING(recording_id)
                    UNION ALL
                    SELECT o.user_track_ref_id, l.external_reference_id
                    FROM owned o JOIN library.user_track_ref_external_reference l
                      USING(user_track_ref_id)
                    WHERE l.relation_role IN ('PRIMARY_SOURCE','IMPORT_EVIDENCE')
                ), mbids AS (
                    SELECT c.user_track_ref_id, min(x.external_id) AS mbid
                    FROM candidates c JOIN identity.external_reference x
                      USING(external_reference_id)
                    JOIN identity.source_provider sp USING(provider_id)
                    WHERE sp.provider_key='musicbrainz' AND sp.deleted_at IS NULL
                      AND x.external_entity_type='RECORDING' AND x.deleted_at IS NULL
                    GROUP BY c.user_track_ref_id HAVING count(DISTINCT x.external_id)=1
                )
                SELECT o.user_track_ref_id, o.recording_id, mbids.mbid
                FROM owned o LEFT JOIN mbids USING(user_track_ref_id)
            """),
                    {"owner": owner, "refs": refs},
                )
            }
            if refs
            else {}
        )
        tracks = []
        for track in source_tracks:
            recording, mbid = identities.get(track.ref, (None, None))
            tracks.append(
                {
                    **track.model_dump(mode="json", exclude={"ref"}),
                    "recording_id": recording,
                    "recording_mbid": mbid
                    or (
                        str(track.recording_mbid)
                        if isinstance(track, MusicShareTrack) and track.recording_mbid
                        else None
                    ),
                }
            )
        return tracks

    @staticmethod
    def _store(
        session: Session,
        owner: UUID,
        namespace: bytes,
        source_tracks: Sequence[SnapshotTrack],
        document: dict[str, Any],
    ) -> UUID:
        encoded = json.dumps(document, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
        if len(encoded.encode()) > 8 * 1024 * 1024:
            raise SnapshotTooLarge
        # Two phone-only recordings can have identical labels. Their private reference IDs
        # distinguish the source versions without exposing the identifiers to a recipient.
        digest = hashlib.sha256(owner.bytes + namespace)
        for track in source_tracks:
            digest.update(b"\x01" + track.ref.bytes if track.ref else b"\x00")
        digest.update(encoded.encode())
        key = digest.digest()
        token = session.scalar(
            text("""
            INSERT INTO playlist.shared_snapshot(token, version_key, document)
            VALUES (:token, :key, CAST(:document AS jsonb))
            ON CONFLICT (version_key) DO NOTHING RETURNING token
        """),
            {"token": uuid4(), "key": key, "document": encoded},
        )
        if token is None:
            token = session.scalar(
                text("SELECT token FROM playlist.shared_snapshot WHERE version_key=:key"),
                {"key": key},
            )
        assert isinstance(token, UUID)
        return token

    def snapshot(self, token: UUID, format_name: str = PLAYLIST_FORMAT) -> dict[str, Any] | None:
        with self.sessions() as session:
            document = session.scalar(
                text("SELECT document FROM playlist.shared_snapshot WHERE token=:token"),
                {"token": token},
            )
            if document is not None and not isinstance(document, dict):
                raise ValueError("Invalid stored playlist snapshot")
            return document if document and document.get("format") == format_name else None
