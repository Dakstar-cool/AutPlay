from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID, uuid4, uuid7

import pytest
from autplay.adapters.external_collections import CollectionReader
from autplay.adapters.postgresql.artist_onboarding import ArtistOnboarding
from autplay.adapters.postgresql.artist_portrait_overrides import ArtistPortraitOverrides
from autplay.adapters.postgresql.catalog_images import store_image
from autplay.adapters.postgresql.enrichment import SqlAlchemyEnrichmentRuntime
from autplay.adapters.postgresql.models.identity import ExternalReferenceRow, SourceProviderRow
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.adapters.postgresql.shared_catalog import enable_bridge_catalog
from autplay.application.external_collections import ExternalCollections
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.domain.recommendations import RecommendationQuery, RecommendationSurface
from sqlalchemy import text

from .test_enrichment_runtime import _model, _report
from .test_library_search import _track
from .test_music_library import owner
from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def test_first_wave_from_import_and_explicit_artist(database_url: str) -> None:
    engine, sessions, uploader, ref, _ = setup(database_url)
    listener = owner(sessions).user_id
    other = owner(sessions).user_id
    welcome = ArtistOnboarding(sessions)
    try:
        publish_audio(sessions, uploader, ref)
        with sessions.begin() as session:
            chosen_ref, _ = _track(session, uploader, title="New song", artist="Chosen")
        publish_audio(sessions, uploader, chosen_ref)
        assert welcome.status(listener) == {
            "pending": True,
            "required_count": 0,
            "imported_artist_ids": [],
        }
        assert welcome.browse(listener, None, "", []) == []
        with sessions.begin() as session:
            session.execute(text("UPDATE catalog.recording SET identity_status='ACTIVE'"))
            session.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
            assert enable_bridge_catalog(session) == 2

        def source(provider: str, path: str, token: str | None) -> dict[str, Any]:
            return {
                "result": {
                    "title": "Favorites",
                    "trackCount": 1,
                    "tracks": [
                        {
                            "track": {
                                "id": "512",
                                "title": "Familiar track",
                                "artists": [{"name": "Artist"}],
                                "durationMs": 180000,
                                "albums": [{"id": 42, "genre": "Pop"}],
                            }
                        }
                    ],
                }
            }

        importer = ExternalCollections(sessions, CollectionReader(source))
        op = uuid4()
        preview = importer.start(
            listener,
            op,
            "https://music.yandex.ru/users/test/playlists/8",
            favorites=True,
            new_copy=False,
        )
        importer.confirm(listener, op, preview["revision"])
        # An imported favorite supplies taste before any listening session or artist selection.
        assert welcome.wheel_profile(listener)["genres"] == {"pop": 1.0}
        with sessions.begin() as session:
            imported_genres = session.scalar(
                text("""
                SELECT payload#>'{metadata_v1,fields,genres}' FROM sync.sync_event
                WHERE user_id=:owner AND aggregate_type='USER_TRACK_REF'
                  AND payload#>'{metadata_v1,fields,genres}' IS NOT NULL
            """),
                {"owner": listener},
            )
            assert imported_genres == ["Pop"]
            # The owner's effective multi-genre metadata supersedes the provider label.
            session.execute(
                text("""
                UPDATE library.track_metadata m SET document=jsonb_set(
                    m.document,'{fields,genres}','["Soul","Jazz"]'::jsonb)
                FROM library.user_track_ref r
                WHERE m.user_track_ref_id=r.user_track_ref_id AND r.user_id=:owner
            """),
                {"owner": listener},
            )
        assert welcome.wheel_profile(listener)["genres"] == {"soul": 0.5, "jazz": 0.5}
        assert welcome.wheel_profile(other) == {"genres": {}, "artists": {}}
        roots = welcome.browse(listener, None, "", [])
        assert roots[0]["track"] == "Familiar track"
        chosen = UUID(welcome.browse(listener, None, "Chosen", [])[0]["id"])
        assert welcome.browse(listener, chosen, "", [UUID(roots[0]["id"])]) == []
        with sessions.begin() as session:
            guest = session.scalar(
                text("""
                INSERT INTO catalog.artist(name,sort_name,normalized_name)
                VALUES ('Guest','Guest','guest') RETURNING artist_id
            """)
            )
            session.execute(
                text("""
                INSERT INTO catalog.artist_credit_name
                    (artist_credit_id,position,artist_id,credited_name,join_phrase,role)
                SELECT artist_credit_id,1,:guest,'Guest','','FEATURED'
                FROM catalog.artist_credit_name WHERE artist_id=:chosen
            """),
                {"guest": guest, "chosen": chosen},
            )
        assert [row["id"] for row in welcome.browse(listener, chosen, "", [])] == [str(guest)]
        assert welcome.browse(listener, chosen, "", [guest]) == []
        with pytest.raises(ValueError, match="artist_unavailable"):
            welcome.finish(listener, [uuid4()])
        state = welcome.status(listener)
        assert state["required_count"] == 3
        assert state["imported_artist_ids"] == [roots[0]["id"]]
        with pytest.raises(ValueError, match="more_artists_required"):
            welcome.finish(listener, [chosen, UUID(roots[0]["id"])], require_minimum=True)
        assert welcome.status(listener)["pending"]
        welcome.finish(listener, [chosen, guest], require_minimum=True)
        welcome.finish(listener, [])
        assert not welcome.status(listener)["pending"] and welcome.status(other)["pending"]
        # A foreign listener's edits do not describe the artist to other accounts.
        # Embedded genres of the actual published variant can be used on a fresh install.
        with sessions.begin() as session:
            session.execute(
                text("""
                INSERT INTO library.track_metadata
                    (user_track_ref_id,revision,generation,state,document,candidates)
                SELECT u.user_track_ref_id,1,1,'READY',
                    jsonb_build_object('fields',jsonb_build_object('genres',jsonb_build_array('Rock')),
                        'provenance',jsonb_build_object('genres',jsonb_build_object(
                            'source','USER','source_id','sha256:'||encode(o.sha256,'hex')))),
                    '[]'::jsonb
                FROM library.user_track_ref u
                JOIN vault.recording_canonical_variant cv USING(recording_id)
                JOIN vault.audio_variant v USING(audio_variant_id)
                JOIN vault.vault_object o USING(vault_object_id)
                WHERE u.user_track_ref_id=:ref
                ON CONFLICT(user_track_ref_id) DO UPDATE SET document=EXCLUDED.document
            """),
                {"ref": chosen_ref},
            )
        assert "rock" not in welcome.wheel_profile(listener)["genres"]
        assert welcome.wheel_profile(listener)["artists"].get("chosen", 0) > 0
        with sessions.begin() as session:
            session.execute(
                text("""
                UPDATE library.track_metadata SET document=jsonb_set(document,
                    '{provenance,genres,source}','"EMBEDDED"') WHERE user_track_ref_id=:ref
            """),
                {"ref": chosen_ref},
            )
        assert welcome.wheel_profile(listener)["genres"] == {"rock": 2.0, "soul": 0.5, "jazz": 0.5}
        runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="2")
        service = RecommendationService(
            snapshots=runtime,
            traces=runtime,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("2")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        )
        query = RecommendationQuery(
            listener, RecommendationSurface.RECOMMENDATIONS, limit=10, seed=123, exploration=0
        )
        result = service.recommend(query)
        weights = [
            next(
                c.provenance["starter_artist_weight"]
                for c in row.contributions
                if "starter_artist_weight" in c.provenance
            )
            for row in result.items
        ]
        assert weights == [5, 4]
        assert (
            service.algorithmic_replay(listener, result.request.recommendation_request_id).items
            == result.items
        )
        assert (
            service.recommend(
                RecommendationQuery(other, RecommendationSurface.RECOMMENDATIONS)
            ).items
            == ()
        )
        with sessions() as session:
            from autplay.application.sync import _bootstrap_projections

            handles = {
                state["recording_id"]
                for kind, _, _, state in _bootstrap_projections(
                    session, listener, include_editions=True
                )
                if kind == "USER_TRACK_REF" and state["resolution_status"] == "RESOLVED"
            }
            assert {str(item.recording_id) for item in result.items} <= handles
            assert (
                session.scalar(
                    text("SELECT count(*) FROM library.listening_event WHERE user_id=:owner"),
                    {"owner": listener},
                )
                == 0
            )
        welcome.finish(other, [])
        assert not welcome.status(other)["pending"]
        with sessions.begin() as session:
            session.execute(
                text(
                    "UPDATE importing.collection_import SET provider='spotify' "
                    "WHERE owner=:owner AND operation_id=:op"
                ),
                {"owner": listener, "op": op},
            )
        assert all(
            row["track"] != "Familiar track" for row in welcome.browse(listener, None, "", [])
        )
        assert len(service.recommend(query).items) == 1
        assert [row["id"] for row in welcome.saved_artists(listener)] == [str(chosen), str(guest)]
        assert welcome.saved_artists(other) == []
        welcome.finish(other, [chosen], replace_existing=True)
        assert [row["id"] for row in welcome.saved_artists(other)] == [str(chosen)]
        welcome.finish(listener, [UUID(roots[0]["id"])], replace_existing=True)
        assert [row["id"] for row in welcome.saved_artists(listener)] == [roots[0]["id"]]
        assert [row.recording_id for row in service.recommend(query).items] == [
            result.items[1].recording_id
        ]
    finally:
        engine.dispose()


def test_new_listener_discovers_three_unseen_artists_from_published_tags(database_url: str) -> None:
    engine, sessions, uploader, anchor_ref, _ = setup(database_url)
    welcome = ArtistOnboarding(sessions)
    listener = owner(sessions).user_id
    try:
        with sessions.begin() as session:
            others = [
                _track(session, uploader, title=f"Solo {n}", artist=f"Other {n}")[0]
                for n in range(5)
            ]
        for ref in [anchor_ref, *others]:
            publish_audio(sessions, uploader, ref)
        with sessions.begin() as session:
            session.execute(text("UPDATE catalog.recording SET identity_status='ACTIVE'"))
            session.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
            assert enable_bridge_catalog(session) == 6
            session.execute(
                text("""
                INSERT INTO library.track_metadata
                    (user_track_ref_id,revision,generation,state,document,candidates)
                SELECT u.user_track_ref_id,1,1,'READY',
                    jsonb_build_object('fields',jsonb_build_object('genres',
                        CASE WHEN u.user_track_ref_id=:anchor THEN '[" Rock ","rock",""]'::jsonb
                             ELSE '["ROCK"]'::jsonb END),
                        'provenance',jsonb_build_object('genres',jsonb_build_object(
                            'source',CASE WHEN u.user_track_ref_id=:private THEN 'USER'
                                ELSE 'EMBEDDED' END,
                            'source_id','sha256:'||encode(o.sha256,'hex')))),
                    '[]'::jsonb
                FROM library.user_track_ref u
                JOIN vault.recording_canonical_variant cv USING(recording_id)
                JOIN vault.audio_variant v USING(audio_variant_id)
                JOIN vault.vault_object o USING(vault_object_id)
                WHERE u.user_id=:uploader
                ON CONFLICT(user_track_ref_id) DO UPDATE SET document=EXCLUDED.document
                """),
                {"anchor": anchor_ref, "private": others[-1], "uploader": uploader.user_id},
            )
        roots = {card["name"]: UUID(card["id"]) for card in welcome.browse(listener, None, "", [])}
        anchor = roots["Artist"]
        private = roots["Other 4"]
        first = welcome.browse(listener, anchor, "", [])
        seen = [UUID(card["id"]) for card in first]
        assert len(set(seen)) == 3 and not {anchor, private}.intersection(seen)
        remaining = welcome.browse(listener, anchor, "", seen)
        assert len(remaining) == 1
        seen.append(UUID(remaining[0]["id"]))
        assert set(seen) == set(roots.values()) - {anchor, private}
        assert welcome.browse(listener, anchor, "", seen) == []
        assert welcome.browse(uploader.user_id, anchor, "", seen)[0]["id"] == str(private)
        with sessions.begin() as session:
            session.execute(
                text("""
                UPDATE library.track_metadata SET document=jsonb_set(document,
                    '{provenance,genres,source_id}','"wrong-variant"'::jsonb)
                WHERE user_track_ref_id=:id
                """),
                {"id": anchor_ref},
            )
        assert welcome.browse(listener, anchor, "", []) == []
    finally:
        engine.dispose()


def test_related_tags_require_active_model_and_playable_variant(database_url: str) -> None:
    engine, sessions, listener, ref, _ = setup(database_url)
    welcome = ArtistOnboarding(sessions)
    runtime = SqlAlchemyEnrichmentRuntime(sessions)
    try:
        model, artifact, preprocessing = _model("related")
        runtime.register(
            model,
            artifact_manifest=artifact,
            preprocessing_manifest=preprocessing,
            license_review_reference="review://p12/related",
        )
        with sessions.begin() as session:
            other, _ = _track(session, listener, title="Solo", artist="Other")
        variants = [publish_audio(sessions, listener, item) for item in (ref, other)]
        with sessions.begin() as session:
            session.execute(
                text("""
                WITH job AS (
                    INSERT INTO jobs.job (job_type,schema_version)
                    VALUES ('ml.audio-embedding',1) RETURNING job_id
                )
                INSERT INTO ml.recording_tag_set
                    (recording_id,embedding_model_id,audio_variant_id,output_schema_version,
                     tag_document,result_sha256,preprocessing_input_sha256,
                     producing_job_id,producing_attempt_no)
                SELECT recording_id,:model,audio_variant_id,1,
                       '[{"key":"rock","score": 0.5},{"key":"invalid","score":"?"}]',
                       :digest,:digest,job_id,1
                FROM vault.audio_variant CROSS JOIN job WHERE audio_variant_id=ANY(:variants)
                """),
                {"model": model.embedding_model_id, "digest": bytes(32), "variants": variants},
            )
        uid = listener.user_id
        anchor = UUID(welcome.browse(uid, None, "Artist", [])[0]["id"])
        assert welcome.browse(uid, anchor, "", []) == []
        report = runtime.save_benchmark(
            model.embedding_model_id, _report(model, label="related"), decision="APPROVED"
        )
        runtime.activate(
            task="AUDIO_EMBEDDING",
            target_model_id=model.embedding_model_id,
            benchmark_report_sha256=report,
            rollback_until=datetime.now(UTC) + timedelta(days=7),
        )
        assert [card["name"] for card in welcome.browse(uid, anchor, "", [])] == ["Other"]
        with sessions.begin() as session:
            session.execute(
                text("UPDATE vault.audio_variant SET deleted_at=now() WHERE audio_variant_id=:id"),
                {"id": variants[1]},
            )
        assert welcome.browse(uid, None, "Other", [])
        assert welcome.browse(uid, anchor, "", []) == []
    finally:
        engine.dispose()


def test_choices_use_unique_mbid_and_only_named_public_portraits(database_url: str) -> None:
    engine, sessions, uploader, ref, _ = setup(database_url)
    welcome = ArtistOnboarding(sessions)
    portraits = ArtistPortraitOverrides(sessions)
    listener = owner(sessions).user_id
    try:
        publish_audio(sessions, uploader, ref)
        artist = UUID(welcome.browse(uploader.user_id, None, "", [])[0]["id"])
        mbid = uuid4()
        photo = b"\xff\xd8\xffpublic-portrait"
        with sessions.begin() as session:
            provider = SourceProviderRow(
                provider_key="musicbrainz",
                display_name="MusicBrainz",
                adapter_id="musicbrainz",
                adapter_version="test",
            )
            session.add(provider)
            session.flush()
            session.add(
                ExternalReferenceRow(
                    provider_id=provider.provider_id,
                    external_entity_type="ARTIST",
                    external_id=str(mbid),
                    market_scope="GLOBAL",
                    artist_id=artist,
                )
            )
            session.execute(
                text("""
                INSERT INTO library.track_metadata
                    (user_track_ref_id,revision,generation,state,document,candidates)
                VALUES (:id,1,1,'READY',jsonb_build_object('catalog_artist_image_v1',
                    jsonb_build_object('provider','DEEZER','artist_id','42','name','Artist',
                        'credit','Artist','sha256',CAST(:sha AS text))),'[]'::jsonb)
                ON CONFLICT(user_track_ref_id) DO UPDATE SET document=EXCLUDED.document
                """),
                {"id": ref, "sha": store_image(session, photo)},
            )
        assert portraits.artwork(artist, False, include_catalog=True) is None
        with sessions.begin() as session:
            session.execute(text("UPDATE catalog.recording SET identity_status='ACTIVE'"))
            session.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
            assert enable_bridge_catalog(session) == 1
        cards = welcome.browse(listener, None, "", [])
        assert cards[0]["id"] == str(artist) and cards[0]["artist_mbid"] == str(mbid)
        welcome.finish(listener, [artist], require_minimum=True)
        assert welcome.saved_artists(listener)[0]["artist_mbid"] == str(mbid)
        assert portraits.artwork(artist, False) is None
        assert portraits.artwork(artist, False, include_catalog=True) == photo
        with sessions.begin() as session:
            session.execute(
                text("""
                UPDATE library.track_metadata SET document=jsonb_set(document,
                    '{catalog_artist_image_v1,name}','"Another"'::jsonb)
                WHERE user_track_ref_id=:ref
            """),
                {"ref": ref},
            )
        assert portraits.artwork(artist, False, include_catalog=True) is None
    finally:
        engine.dispose()


def test_wheel_profile_splits_votes_per_artist_recording_and_distinct_genre(
    database_url: str,
) -> None:
    engine, sessions, listener, solo, _ = setup(database_url)
    welcome = ArtistOnboarding(sessions)
    try:
        with sessions.begin() as session:
            duet, _ = _track(session, listener, title="Duet", artist="Second")
        for ref in (solo, duet):
            publish_audio(sessions, listener, ref)
        first = UUID(welcome.browse(listener.user_id, None, "Artist", [])[0]["id"])
        second = UUID(welcome.browse(listener.user_id, None, "Second", [])[0]["id"])
        with sessions.begin() as session:
            session.execute(
                text("""
                INSERT INTO catalog.artist_credit_name
                    (artist_credit_id,position,artist_id,credited_name,join_phrase,role)
                SELECT artist_credit_id,1,:first,'Artist','','FEATURED'
                FROM catalog.artist_credit_name WHERE artist_id=:second
                """),
                {"first": first, "second": second},
            )
            session.execute(
                text("""
                INSERT INTO library.track_metadata
                    (user_track_ref_id,revision,generation,state,document,candidates)
                VALUES (:ref,1,1,'READY',jsonb_build_object('fields',
                    jsonb_build_object('genres',CAST(:genres AS jsonb))),'[]'::jsonb)
                ON CONFLICT(user_track_ref_id) DO UPDATE SET document=EXCLUDED.document
                """),
                [
                    {"ref": solo, "genres": '["Folk"," folk ","Soul",""]'},
                    {"ref": duet, "genres": '["Jazz"]'},
                ],
            )
        # These private recordings have no published variants. Only the owner can use their tags.
        welcome.finish(listener.user_id, [first, second])
        assert welcome.wheel_profile(listener.user_id) == {
            "genres": {"jazz": 1.5, "folk": 0.25, "soul": 0.25},
            "artists": {},
        }
        welcome.finish(listener.user_id, [second], replace_existing=True)
        assert welcome.wheel_profile(listener.user_id) == {"genres": {"jazz": 1.0}, "artists": {}}
    finally:
        engine.dispose()


def test_artist_welcome_http_uses_authenticated_account(database_url: str) -> None:
    from secrets import token_hex
    from unittest.mock import Mock

    from autplay.entrypoints.api import create_app
    from autplay.runtime.settings import ApiSettings
    from pydantic import SecretStr
    from sqlalchemy import create_engine
    from sqlalchemy.orm import sessionmaker
    from starlette.testclient import TestClient

    engine = create_engine(database_url)
    auth = Mock(spec_set=["authenticate_access"])
    auth.authenticate_access.return_value = owner(sessionmaker(engine))
    engine.dispose()
    settings = ApiSettings(
        database_url=SecretStr(database_url),
        auth_signing_secret=SecretStr(token_hex(32)),
        public_access_source_hmac_secret=SecretStr(token_hex(32)),
    )
    app = create_app(settings, auth_service=auth)
    route = "/api/v1/artist-onboarding"
    with TestClient(app) as client:
        assert client.get(route).status_code == 401
        assert client.get(route + "/preferences").status_code == 401
        themes = route + "/playlist-themes"
        proof = {"titles": {str(uuid4()): "a" * 64}}
        assert client.post(themes, json=proof).status_code == 401
        assert client.put(route + "/preferences", json={"artists": []}).status_code == 401
        client.headers.update({"Authorization": "Bearer good"})
        assert client.get(route).json() == {
            "pending": True,
            "required_count": 0,
            "imported_artist_ids": [],
        }
        assert client.post(route + "/browse", json={"query": ""}).json() == {"artists": []}
        assert (
            client.post(route + "/finish", json={"artists": [], "owner": str(uuid4())}).status_code
            == 422
        )
        assert client.post(route + "/finish", json={"artists": [str(uuid4())]}).status_code == 409
        assert client.post(
            route + "/finish", json={"artists": [], "require_minimum": True}
        ).json() == {"pending": False}
        assert client.get(route).json() == {
            "pending": False,
            "required_count": 0,
            "imported_artist_ids": [],
        }
        assert client.get(route + "/wheel-profile").json() == {"genres": {}, "artists": {}}
        assert client.post(themes, json=proof).json() == {"playlists": {}}
        assert client.post(themes, json={**proof, "owner": str(uuid4())}).status_code == 422
        assert client.post(themes, json={"titles": {str(uuid4()): "private"}}).status_code == 422
        assert client.get(route + "/preferences").json() == {"artists": []}
        assert (
            client.put(route + "/preferences", json={"artists": [str(uuid4())]}).status_code == 409
        )
        assert client.put(route + "/preferences", json={"artists": []}).json() == {"pending": False}
