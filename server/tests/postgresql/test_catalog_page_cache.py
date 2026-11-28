import json
from collections.abc import Callable
from contextlib import nullcontext
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
from sqlalchemy import create_engine, func, select
from sqlalchemy.orm import sessionmaker

from autplay.adapters.postgresql.catalog_images import (
    deezer_portrait_key,
    edition_artwork_key,
    group_artwork_key,
    release_artwork_key,
    retain_public_artwork,
    store_image,
)
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    CatalogBrowsePageRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.track_metadata import MetadataArtworkRow, TrackMetadataRow
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.music_discovery import (
    MusicDiscoveryCard,
    MusicDiscoveryEntity,
    MusicDiscoveryKind,
    MusicDiscoveryPage,
)
from autplay.ports.track_metadata import MetadataProviderError


def test_catalog_serves_stale_during_provider_backoff_and_bounds_search_history(
    database_url: str,
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    cache = CatalogPageCache(sessions)
    prefix = "musicbrainz:query-v1:"
    key = prefix + "artist-name:group"
    previous: dict[str, object] = {"artists": ["Ice Nine Kills"]}
    try:
        with sessions.begin() as session:
            stale = datetime.now(UTC) - timedelta(days=1)
            for i in range(256):
                session.add(
                    CatalogBrowsePageRow(page_key=f"{prefix}{i}", document={}, observed_at=stale)
                )
            session.add(
                CatalogBrowsePageRow(
                    page_key="vault-display:unrelated", document=previous, observed_at=stale
                )
            )
        assert cache.read(key, lambda: previous) == previous
        with sessions.begin() as session:
            row = session.get(CatalogBrowsePageRow, key)
            assert row is not None
            row.observed_at = stale
            assert session.get(CatalogBrowsePageRow, "vault-display:unrelated") is not None
            assert (
                session.scalar(
                    select(func.count())
                    .select_from(CatalogBrowsePageRow)
                    .where(CatalogBrowsePageRow.page_key.startswith(prefix))
                )
                == 256
            )
        down = Mock(side_effect=MetadataProviderError("busy", retry_after_seconds=90))
        assert cache.read(key, down) == previous
        assert cache.read(key, down) == previous
        assert down.call_count == 1
        for _ in range(2):
            with pytest.raises(MetadataProviderError) as failure:
                cache.read("cold", down)
            assert 1 <= failure.value.retry_after_seconds <= 90
        assert down.call_count == 2
    finally:
        engine.dispose()


def test_exact_artist_identity_is_public_and_reused_across_accounts(database_url: str) -> None:
    engine = create_engine(database_url)
    artist = uuid4()
    reader = Mock(
        return_value=json.dumps(
            {
                "count": 2,
                "artists": [
                    {"name": "ICE NINE KILLERS", "id": str(uuid4())},
                    {"name": "Ice Nine Kills", "id": str(artist)},
                ],
            }
        ).encode()
    )
    try:
        for _ in range(2):
            service = MusicDiscoveryService(Mock(), CatalogPageCache(sessionmaker(engine)), reader)
            owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
            assert service.artist_by_name(owner, "Ice Nine Kills", None, None) == str(artist)
        assert reader.call_count == 1
    finally:
        engine.dispose()


def test_public_card_and_group_cover_survive_external_catalog_outage(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    release, group = uuid4(), uuid4()
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    card = MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE, release, "Play Dead", release_group_id=group
    )
    provider = Mock()
    provider.search.return_value = MusicDiscoveryPage((card,), 25, 0, 1, 1)
    cover = b"\xff\xd8\xffgroup"

    def external(_principal: Principal, url: str) -> bytes | None:
        if url.endswith(f"/release/{release}/front-500"):
            return None
        assert url.endswith(f"/release-group/{group}/front-500")
        return cover

    reader = Mock(side_effect=external)
    cache = CatalogPageCache(sessions)
    service = MusicDiscoveryService(lambda _: nullcontext(provider), cache, reader)
    tasks: list[Callable[[], None]] = []
    try:
        initial = service.search(
            owner, "Play Dead", MusicDiscoveryKind.ALBUM, schedule=tasks.append
        )
        assert initial["items"] == [card.view()]
        stored = cache.saved(f"musicbrainz:card-v1:release:{release}")
        assert stored is not None and stored[0] == card.view()
        assert service.deferred_artwork(owner, "release", release, tasks.append) is None
        reader.assert_not_called()
        tasks.pop(0)()
        tasks.pop(0)()
        assert reader.call_count == 2
        group_document = cache.saved(group_artwork_key(group))
        alias = cache.saved(release_artwork_key(release))
        assert group_document is not None and alias is not None
        assert alias[0] == group_document[0] and set(alias[0]) == {"image_sha256"}
        exact = cache.saved_artwork(edition_artwork_key(release))
        assert exact is not None and exact[0] is None
        with sessions.begin() as session:
            for row in session.scalars(select(CatalogBrowsePageRow)):
                row.observed_at = datetime.now(UTC) - timedelta(days=2)
            assert session.scalar(select(func.count()).select_from(MetadataArtworkRow)) == 1
            assert session.scalar(select(func.count()).select_from(AudioVariantRow)) == 0
            assert session.scalar(select(func.count()).select_from(UserTrackRefRow)) == 0

        reader.side_effect = MetadataProviderError("provider_down")
        provider.search.side_effect = MetadataProviderError("provider_down")
        returning = MusicDiscoveryService(
            lambda _: nullcontext(provider), CatalogPageCache(sessions), reader
        )
        other = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
        assert (
            returning.search(other, "Play Dead", MusicDiscoveryKind.ALBUM, schedule=tasks.append)
            == initial
        )
        assert returning.deferred_artwork(other, "release", release, tasks.append) == cover
        assert reader.call_count == 2 and provider.search.call_count == 1
        assert len(tasks) == 2  # warm artwork prefetch and a stale catalogue refresh
    finally:
        engine.dispose()


def test_only_verified_images_are_indexed_from_vault_metadata(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    cache = CatalogPageCache(sessions)
    release, group = uuid4(), uuid4()
    release_key = edition_artwork_key(release)
    group_key = group_artwork_key(group)
    edition_image = b"\xff\xd8\xffedition"
    group_image = b"\xff\xd8\xffgroup"
    portrait = b"\xff\xd8\xffportrait"
    evidence = f"musicbrainz:release:{release}"
    try:
        with sessions.begin() as session:
            fields = {"mb_release_id": str(release), "mb_release_group_id": str(group)}
            row = TrackMetadataRow(
                artwork_sha256=store_image(session, edition_image),
                document={"fields": fields, "artwork_source": {"source": "EMBEDDED"}},
            )
            retain_public_artwork(session, row)
        assert cache.saved_artwork(release_key) is None
        with sessions.begin() as session:
            row.document = {
                "fields": fields,
                "provenance": {
                    "mb_release_id": {"source": "MUSICBRAINZ", "source_id": evidence},
                    "mb_release_group_id": {"source": "MUSICBRAINZ", "source_id": evidence},
                },
                "artwork_source": {"source": "MUSICBRAINZ", "source_id": evidence},
                "catalog_artist_image_v1": {
                    "provider": "DEEZER",
                    "artist_id": "12345",
                    "sha256": store_image(session, portrait),
                },
            }
            retain_public_artwork(session, row)
            row.artwork_sha256 = store_image(session, group_image)
            row.document["artwork_source"] = {
                "source": "PUBLIC_CATALOG",
                "source_id": f"COVER_ART_ARCHIVE:release-group:{group}",
                "match_basis": "selected_release_group",
            }
            retain_public_artwork(session, row)
        saved_release = cache.saved_artwork(release_key)
        saved_group = cache.saved_artwork(group_key)
        saved_portrait = cache.saved_artwork(deezer_portrait_key("12345"))
        assert saved_release is not None and saved_release[0] == edition_image
        assert saved_group is not None and saved_group[0] == group_image
        assert saved_portrait is not None and saved_portrait[0] == portrait
    finally:
        engine.dispose()
