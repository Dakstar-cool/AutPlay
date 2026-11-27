import json
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import uuid4

import pytest
from sqlalchemy import create_engine, func, select
from sqlalchemy.orm import sessionmaker

from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.models import CatalogBrowsePageRow
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.domain.auth import AccountRole, Principal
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
