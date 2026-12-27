"""A secondary image outage must not shorten the provider's retry interval."""

from dataclasses import replace
from datetime import UTC, datetime
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock
from uuid import UUID

import pytest
from autplay.adapters.public_track_metadata import MusicBrainzMetadataProvider
from autplay.application.track_metadata import METADATA_JOB
from autplay.application.track_metadata_worker import TrackMetadataHandler
from autplay.domain.jobs import JobLease, LeaseFence, RetryableJobError
from autplay.ports.track_metadata import MetadataProviderError


@pytest.mark.parametrize(
    "search_wait,first_image_wait,last_image_wait",
    [(300, 30, 10), (30, 300, 10), (30, 10, 300)],
)
def test_overlapping_provider_outages_keep_longest_retry_after(
    search_wait: int, first_image_wait: int, last_image_wait: int
) -> None:
    service = MagicMock()
    service.sessions.begin.return_value.__enter__.return_value.scalar.return_value = False
    service.locked_job.return_value = (
        SimpleNamespace(
            user_id=UUID(int=1),
            raw_title="Test track",
            raw_artist="Test artist",
            raw_album=None,
            raw_duration_ms=180000,
            recording_id=None,
        ),
        SimpleNamespace(document={}, artwork_sha256=None),
    )
    service.catalogue_context.return_value = None
    provider = Mock(spec=MusicBrainzMetadataProvider)
    provider.search.side_effect = MetadataProviderError(
        "metadata_provider_busy", retry_after_seconds=search_wait
    )
    provider.find_deezer_artwork.side_effect = MetadataProviderError(
        "metadata_network_unavailable", retry_after_seconds=first_image_wait
    )
    provider.find_yandex_artwork.side_effect = MetadataProviderError(
        "metadata_network_unavailable", retry_after_seconds=last_image_wait
    )
    provider.find_listenbrainz_cover.return_value = None
    provider.find_publisher_cover.return_value = None
    provider.find_archive_cover.return_value = None
    handler = TrackMetadataHandler(service, Mock(), provider, audio=None, freeze_renewals=Mock())
    lease = JobLease(
        fence=LeaseFence(UUID(int=2), "metadata", 3),
        key=METADATA_JOB,
        user_id=UUID(int=1),
        priority=3,
        payload={"user_track_ref_id": str(UUID(int=3)), "generation": 1},
        checkpoint=None,
        lease_deadline=datetime(2040, 1, 1, tzinfo=UTC),
        cancel_requested_at=None,
        resource_wait_count=2,
    )

    with pytest.raises(RetryableJobError) as failure:
        handler(Mock(), lease)

    provider.find_yandex_artwork.assert_called_once()
    assert failure.value.error.detail["retry_after_seconds"] == max(
        search_wait, first_image_wait, last_image_wait
    )
    assert service.apply_worker.call_args.kwargs["state"] == "RETRY"

    # The next delivery has its own retry interval, even if the handler is reused.
    provider.search.side_effect = MetadataProviderError(
        "metadata_provider_busy", retry_after_seconds=7
    )
    provider.find_deezer_artwork.side_effect = None
    provider.find_deezer_artwork.return_value = None
    provider.find_yandex_artwork.side_effect = None
    provider.find_yandex_artwork.return_value = None
    provider.find_original_artwork.return_value = None
    with pytest.raises(RetryableJobError) as second:
        handler(Mock(), replace(lease, fence=replace(lease.fence, attempt_no=4)))
    assert second.value.error.detail["retry_after_seconds"] == 7
