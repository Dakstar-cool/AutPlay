"""Release eligibility, durable handoff and restart behaviour without provider I/O."""

from __future__ import annotations

import json
from dataclasses import replace
from datetime import UTC, date, datetime, timedelta
from itertools import permutations
from pathlib import Path
from typing import Any
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.popular_release_sources import ReleaseScan
from autplay.application.popular_releases import (
    POPULAR_RELEASE_JOB,
    PopularReleaseHandler,
    PopularReleaseWatcher,
    read_release_settings,
)
from autplay.domain.jobs import (
    JobLease,
    LeaseFence,
    RetryableJobError,
    TerminalJobError,
    validate_job_document,
)
from autplay.domain.popular_releases import (
    ReleasePolicy,
    ReleaseSignal,
    ReleaseTrack,
    merge_tracks,
    precise_date,
    same_recording,
)
from autplay.entrypoints.release_sources import main

TODAY = date(2026, 11, 30)
NOW = datetime(2026, 11, 30, 12, tzinfo=UTC)
LINKED_ID = "123456789ab"
RECORDING_MBID = "d42ebeb5-adbf-4cb6-b042-eaa37023ff41"


def track(**changes: Any) -> ReleaseTrack:
    return replace(
        ReleaseTrack(
            "Artist",
            "Song",
            "apple:1",
            (ReleaseSignal("apple", "apple", "us", 1),),
            first_released_on=TODAY,
            duration_ms=180000,
        ),
        **changes,
    )


def downloadable_track() -> ReleaseTrack:
    return track(recording_mbid=RECORDING_MBID, verified_youtube_ids=(LINKED_ID,))


@pytest.mark.parametrize("raw", ["2026", "2026-11", "2026-11-31", "2026-11-30T00:00:00Z", None])
def test_partial_or_invalid_dates_are_not_invented(raw: object) -> None:
    assert precise_date(raw) is None


@pytest.mark.parametrize(
    ("changes", "expected"),
    [
        ({}, "eligible"),
        ({"first_released_on": TODAY - timedelta(days=29)}, "eligible"),
        ({"first_released_on": TODAY - timedelta(days=30)}, "outside_release_window"),
        ({"first_released_on": TODAY + timedelta(days=1)}, "future_release"),
        ({"first_released_on": None}, "date_unknown"),
        ({"first_released_on": None, "released_on": TODAY}, "first_release_unverified"),
        ({"released_on": TODAY, "first_released_on": date(1990, 1, 1)}, "outside_release_window"),
        ({"duration_ms": None}, "insufficient_match_evidence"),
        ({"signals": (ReleaseSignal("spotify", "spotify"),)}, "popularity_unverified"),
    ],
)
def test_only_fresh_dated_ranked_matchable_recordings_can_queue(
    changes: dict[str, Any],
    expected: str,
) -> None:
    assert ReleasePolicy().reason(track(**changes), TODAY) == expected


def test_release_payload_passes_real_job_validator_and_roundtrips() -> None:
    value = replace(downloadable_track(), isrcs=("USAAA2600001",))
    payload = validate_job_document({"track": value.document()}, field="payload")
    assert ReleaseTrack.parse(json.loads(json.dumps(payload))["track"]) == value


def test_ranking_does_not_double_count_apple_countries_or_chartmetric_mirror() -> None:
    value = track(
        signals=(
            ReleaseSignal("apple", "apple", "us", 1),
            ReleaseSignal("apple", "apple", "gb", 2),
            ReleaseSignal("chartmetric", "apple", "us", 1),
            ReleaseSignal("musicbrainz", "musicbrainz"),
        )
    )
    assert value.score == 1
    assert (
        replace(value, signals=(*value.signals, ReleaseSignal("lastfm", "lastfm", rank=1))).score
        == 2
    )


@pytest.mark.parametrize(
    "changes",
    [
        {"title": "Song (Live)"},
        {"title": "Song (Clean)"},
        {"artist": "Other Artist"},
        {"duration_ms": 183000},
        {"explicit": False},
        {"isrcs": ("USAAA2600002",), "recording_mbid": None},
        {"isrcs": ("USAAA2600002",)},
        {"recording_mbid": str(uuid4())},
    ],
)
def test_conflicting_editions_are_not_merged(changes: dict[str, Any]) -> None:
    left = track(explicit=True, isrcs=("USAAA2600001",), recording_mbid=str(uuid4()))
    right = replace(left, **changes)
    assert not same_recording(left, right)
    assert len(merge_tracks([left, right])) == 2


def test_enrichment_preserves_earliest_release_and_new_identifiers() -> None:
    old = date(2000, 1, 1)
    first = track(first_released_on=None, released_on=TODAY)
    mb = track(
        first_released_on=old,
        recording_mbid=str(uuid4()),
        signals=(ReleaseSignal("musicbrainz", "musicbrainz"),),
    )
    [merged] = merge_tracks([first, mb])
    assert merged.first_released_on == old and merged.recording_mbid == mb.recording_mbid
    assert ReleasePolicy().reason(merged, TODAY) == "outside_release_window"


def test_conflicting_durations_without_external_ids_cannot_share_a_job_key() -> None:
    original = track()
    longer = replace(original, duration_ms=190000)
    assert not same_recording(original, longer)
    assert original.key != longer.key


def test_chart_evidence_shared_by_clean_and_explicit_versions_is_ambiguous_in_any_order() -> None:
    chart = track()
    clean = replace(
        downloadable_track(),
        explicit=False,
        signals=(ReleaseSignal("musicbrainz", "musicbrainz"),),
    )
    explicit = replace(
        clean, recording_mbid=str(uuid4()), explicit=True, verified_youtube_ids=("123456789ac",)
    )
    expected = merge_tracks([clean, explicit, chart])
    for rows in permutations((chart, clean, explicit)):
        assert merge_tracks(list(rows)) == expected
    [ranked] = [row for row in expected if row.score]
    assert ranked.recording_mbid is None
    assert ReleasePolicy().queue_reason(ranked, TODAY) == "recording_ambiguous"
    assert merge_tracks(expected) == expected


def config(path: Path, *, enabled: bool = False) -> Path:
    path.write_text("[popular_releases]\nauto_download = " + str(enabled).lower() + "\n")
    return path


def watcher(
    tmp_path: Path, *, enabled: bool = False, queue_enabled: bool = True
) -> tuple[PopularReleaseWatcher, Mock, Mock]:
    scan = Mock(
        return_value=ReleaseScan([downloadable_track()], {"apple": {"state": "ok", "observed": 1}})
    )
    queue = Mock()
    queue.enqueue.return_value = {downloadable_track().key: "queued"}
    value = PopularReleaseWatcher(
        config(tmp_path / "sources.toml", enabled=enabled),
        tmp_path / "state/report.json",
        queue,
        Mock(),
        scan,
        downloads_enabled=lambda: queue_enabled,
    )
    return value, queue, scan


def test_preview_does_not_enqueue_and_restart_observes_scan_interval(tmp_path: Path) -> None:
    value, queue, scan = watcher(tmp_path)
    document = value.tick(now=NOW)
    assert document and document["queue"] == {} and document["queue_enabled"] is False
    queue.enqueue.assert_not_called()
    restarted = PopularReleaseWatcher(value.config, value.report, queue, Mock(), scan)
    assert restarted.tick(now=NOW + timedelta(hours=11)) is None
    assert scan.call_count == 1
    assert restarted.tick(now=NOW + timedelta(hours=12))
    assert scan.call_count == 2


def test_config_enable_takes_effect_without_waiting_twelve_hours(tmp_path: Path) -> None:
    value, queue, _ = watcher(tmp_path)
    value.tick(now=NOW)
    config(value.config, enabled=True)
    document = value.tick(now=NOW + timedelta(minutes=1))
    assert document and document["queue"] == {downloadable_track().key: "queued"}
    queue.enqueue.assert_called_once()


def test_disabled_bridge_download_lane_cannot_accumulate_jobs(tmp_path: Path) -> None:
    value, queue, _ = watcher(tmp_path, enabled=True, queue_enabled=False)
    assert value.tick(now=NOW)["queue_enabled"] is False  # type: ignore[index]
    queue.enqueue.assert_not_called()


def test_disabling_downloads_during_scan_prevents_enqueuing(tmp_path: Path) -> None:
    value, queue, scan = watcher(tmp_path, enabled=True)
    result = scan.return_value

    def disable_during_scan(*args: object) -> Any:
        config(value.config, enabled=False)
        return result

    scan.side_effect = disable_during_scan
    report = value.tick(now=NOW)
    assert report and report["queue_enabled"] is False
    queue.enqueue.assert_not_called()


def test_corrupt_report_is_replaced_without_losing_db_replay_authority(tmp_path: Path) -> None:
    value, queue, scan = watcher(tmp_path, enabled=True)
    value.report.parent.mkdir()
    value.report.write_text("{broken")
    result = value.tick(now=NOW)
    assert result and result["previous_report_invalid"] is True
    assert json.loads(value.report.read_text())["next_scan_at"]
    scan.assert_called_once()
    queue.enqueue.assert_called_once()


def test_enqueue_failure_does_not_write_a_success_report(tmp_path: Path) -> None:
    value, queue, _ = watcher(tmp_path, enabled=True)
    queue.enqueue.side_effect = RuntimeError("database unavailable")
    with pytest.raises(RuntimeError):
        value.tick(now=NOW)
    assert not value.report.exists()
    assert not list(value.report.parent.glob("*"))


@pytest.mark.parametrize("force", [False, True])
def test_retry_after_survives_temporarily_disabled_source_and_restart(
    tmp_path: Path, force: bool
) -> None:
    value, queue, scan = watcher(tmp_path)
    deadline = NOW + timedelta(days=1)
    # Upgrade from a report written by a version without a separate deadline file.
    value.report.parent.mkdir()
    value.report.write_text(
        json.dumps(
            {
                "next_scan_at": (NOW + timedelta(hours=12)).isoformat(),
                "sources": {
                    "apple": {"retry_at": deadline.isoformat(), "note": "fixture-private"},
                    "unknown": {"retry_at": deadline.isoformat()},
                },
            }
        )
    )
    value.config.write_text("[popular_releases]\nsources=['deezer']\n")
    scan.return_value = ReleaseScan([], {"deezer": {"state": "empty"}})
    disabled = value.tick(now=NOW + timedelta(hours=1))
    assert disabled and "apple" not in disabled["sources"]

    value.config.write_text("[popular_releases]\nsources=['apple','deezer']\n")
    restarted = PopularReleaseWatcher(value.config, value.report, queue, Mock(), scan)
    report = restarted.tick(now=NOW + timedelta(hours=2), force=force)
    assert scan.call_args.args[0].policy.sources == ("deezer",)
    assert report and report["sources"]["apple"]["retry_at"] == deadline.isoformat()
    assert report["sources"]["apple"]["state"] == "cooldown"
    assert "fixture-private" not in value.report.read_text()
    assert report["next_scan_at"] == (NOW + timedelta(hours=14)).isoformat()
    assert restarted.tick(now=deadline, force=True)
    assert scan.call_args.args[0].policy.sources == ("apple", "deezer")


@pytest.mark.parametrize("existing", [False, True])
def test_retry_after_survives_failed_enqueue_without_publishing_success(
    tmp_path: Path, existing: bool
) -> None:
    value, queue, scan = watcher(tmp_path, enabled=True)
    value.config.write_text("[popular_releases]\nauto_download=true\nsources=['apple','deezer']\n")
    if existing:
        assert value.tick(now=NOW - timedelta(days=1))
    previous = value.report.read_bytes() if existing else None
    status = {"state": "partial", "error": "temporarily_unavailable", "retry_after": 86400}
    scan.return_value = ReleaseScan(
        [downloadable_track()],
        {"apple": status, "deezer": {"state": "empty"}, "unknown": dict(status)},
    )
    queue.enqueue.side_effect = RuntimeError("fixture-private")
    with pytest.raises(RuntimeError, match="fixture-private"):
        value.tick(now=NOW)
    assert (value.report.read_bytes() if value.report.exists() else None) == previous
    assert value.last_success_at == (NOW - timedelta(days=1) if existing else None)

    scan.return_value = ReleaseScan([], {"deezer": {"state": "empty"}})
    queue.enqueue.side_effect = None
    restarted = PopularReleaseWatcher(value.config, value.report, queue, Mock(), scan)
    report = restarted.tick(now=NOW + timedelta(hours=1), force=True)
    assert scan.call_args.args[0].policy.sources == ("deezer",)
    assert report and report["sources"]["apple"]["state"] == "cooldown"
    deadline = NOW + timedelta(days=1)
    assert report["sources"]["apple"]["retry_at"] == deadline.isoformat()
    assert json.loads((value.report.parent / "report.json.retry.json").read_text()) == {
        "apple": deadline.isoformat()
    }
    restarted.tick(now=deadline, force=True)
    assert scan.call_args.args[0].policy.sources == ("apple", "deezer")


def test_retry_after_keeps_longest_deadline_per_source_and_prunes_expired(
    tmp_path: Path,
) -> None:
    value, _, scan = watcher(tmp_path)
    value.config.write_text("[popular_releases]\nsources=['apple','deezer']\n")
    value.report.parent.mkdir()
    retry = value.report.parent / "report.json.retry.json"
    early, first, last = ((NOW + timedelta(hours=h)).isoformat() for h in (1, 3, 5))
    retry.write_text(json.dumps({"apple": early, "deezer": last}))
    value.report.write_text(
        json.dumps(
            {
                "next_scan_at": NOW.isoformat(),
                "sources": {"apple": {"retry_at": first}, "deezer": {"retry_at": early}},
            }
        )
    )
    report = value.tick(now=NOW, force=True)
    assert report and report["next_scan_at"] == first
    scan.assert_not_called()
    assert json.loads(retry.read_text()) == {"apple": first, "deezer": last}

    value.report.write_text("{broken")
    assert value.tick(now=NOW + timedelta(hours=3), force=True)
    assert scan.call_args.args[0].policy.sources == ("apple",)
    assert json.loads(retry.read_text()) == {"deezer": last}


@pytest.mark.parametrize("invalid", ['{"apple":"2026-12-01T10:00:00"}', "[]", " " * 4097])
def test_invalid_retry_file_cannot_force_an_early_request(tmp_path: Path, invalid: str) -> None:
    value, queue, scan = watcher(tmp_path, enabled=True)
    value.report.parent.mkdir()
    (value.report.parent / "report.json.retry.json").write_text(invalid)
    with pytest.raises(ValueError, match="release_retry_state_invalid"):
        value.tick(now=NOW, force=True)
    scan.assert_not_called()
    queue.enqueue.assert_not_called()
    assert not value.report.exists()


def test_all_sources_failing_retry_in_one_hour(tmp_path: Path) -> None:
    value, _, scan = watcher(tmp_path)
    scan.return_value = ReleaseScan([], {"apple": {"state": "network_unavailable"}})
    result = value.tick(now=NOW)
    assert result and datetime.fromisoformat(result["next_scan_at"]) == NOW + timedelta(hours=1)


def test_last_success_survives_source_failure_and_restart(tmp_path: Path) -> None:
    value, queue, scan = watcher(tmp_path)
    assert value.tick(now=NOW)
    restarted = PopularReleaseWatcher(value.config, value.report, queue, Mock(), scan)
    scan.return_value = ReleaseScan([], {"apple": {"state": "network_unavailable"}})
    report = restarted.tick(now=NOW + timedelta(hours=12))
    assert report and report["last_success_at"] == NOW.isoformat()
    assert restarted.last_success_at == NOW

    scan.side_effect = OSError("fixture")
    with pytest.raises(OSError):
        restarted.tick(force=True, now=NOW + timedelta(hours=13))
    assert restarted.stage == "sources"
    assert restarted.last_success_at == NOW


def test_retry_after_survives_restart_without_blocking_healthy_sources(tmp_path: Path) -> None:
    value, queue, scan = watcher(tmp_path)
    scan.return_value = ReleaseScan(
        [],
        {
            "apple": {"state": "rate_limited", "error": "rate_limited", "retry_after": 86400},
            "deezer": {"state": "ok", "observed": 1},
        },
    )
    value.tick(now=NOW)
    scan.return_value = ReleaseScan([], {"deezer": {"state": "ok", "observed": 1}})
    restarted = PopularReleaseWatcher(value.config, value.report, queue, Mock(), scan)
    result = restarted.tick(now=NOW + timedelta(hours=12))
    assert result and result["sources"]["apple"]["state"] == "cooldown"
    assert "apple" not in scan.call_args.args[0].policy.sources
    assert "deezer" in scan.call_args.args[0].policy.sources
    restarted.tick(now=NOW + timedelta(hours=24))
    assert "apple" in scan.call_args.args[0].policy.sources


@pytest.mark.parametrize(
    "text",
    [
        "[popular_releases]\ndaily_limit = 0",
        "[popular_releases]\nauto_download = 'true'",
        "[popular_releases]\nsources = ['invented']",
        "[popular_releases]\napi_key = 'secret'",
        "[popular_releases]\ndaily_limit = true",
        "[other]\nauto_download = true",
    ],
)
def test_invalid_configuration_is_rejected(tmp_path: Path, text: str) -> None:
    path = tmp_path / "invalid.toml"
    path.write_text(text)
    with pytest.raises((ValueError, TypeError)):
        read_release_settings(path)


def test_cli_config_check_never_opens_network(
    tmp_path: Path, capsys: pytest.CaptureFixture[str], monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.entrypoints import release_sources

    scan = Mock(side_effect=AssertionError("network must not run"))
    monkeypatch.setattr(release_sources, "scan_releases", scan)
    assert main(["--config", str(config(tmp_path / "ok.toml")), "--check-config"]) == 0
    assert json.loads(capsys.readouterr().out)["valid"] is True
    scan.assert_not_called()


def handler_case(
    *, enabled: bool = True, present: bool = False
) -> tuple[PopularReleaseHandler, Mock, JobLease, Mock, Mock]:
    owner = uuid4()
    candidate = {
        "artist": "Artist",
        "title": "Song",
        "duration_ms": 180000,
        "candidate_id": LINKED_ID,
    }
    search, acquire = Mock(return_value=[candidate]), Mock(return_value=uuid4())
    handler = PopularReleaseHandler(
        owner=owner,
        search=search,
        acquire=acquire,
        present=Mock(return_value=present),
        authorize=Mock(),
        enabled=lambda: enabled,
        today=lambda: TODAY,
    )
    lease = JobLease(
        LeaseFence(uuid4(), "release-test", 1),
        POPULAR_RELEASE_JOB,
        owner,
        4,
        {"track": downloadable_track().document()},
        None,
        NOW + timedelta(minutes=5),
        None,
    )
    return handler, Mock(), lease, search, acquire


def test_job_reuses_verified_publisher_and_saved_candidate() -> None:
    handler, context, lease, search, acquire = handler_case()
    handler(context, lease)
    saved = context.checkpoint.call_args_list[0].args[0]
    assert context.checkpoint.call_args.args[0]["result"] == "PUBLISHED"
    acquire.assert_called_once_with(search.return_value[0], context, track=downloadable_track())
    search.reset_mock()
    handler(context, replace(lease, checkpoint=saved))
    search.assert_not_called()


def test_present_track_never_searches_or_downloads() -> None:
    handler, context, lease, search, acquire = handler_case(present=True)
    handler(context, lease)
    search.assert_not_called()
    acquire.assert_not_called()
    assert context.checkpoint.call_args.args[0]["result"] == "ALREADY_PRESENT"


def test_delayed_job_rechecks_the_current_release_window() -> None:
    handler, context, lease, search, acquire = handler_case()
    handler.today = lambda: TODAY + timedelta(days=30)
    handler(context, lease)
    search.assert_not_called()
    acquire.assert_not_called()
    assert context.checkpoint.call_args.args[0]["reason"] == "outside_release_window"


def test_ambiguous_provider_results_do_not_download() -> None:
    handler, context, lease, search, acquire = handler_case()
    search.return_value *= 2
    handler(context, lease)
    acquire.assert_not_called()
    assert context.checkpoint.call_args.args[0]["result"] == "NO_CONFIDENT_MATCH"


def test_search_outage_is_retryable() -> None:
    handler, context, lease, search, acquire = handler_case()
    search.side_effect = TimeoutError()
    with pytest.raises(RetryableJobError):
        handler(context, lease)
    acquire.assert_not_called()


def test_disabled_downloads_and_wrong_owner_cannot_run() -> None:
    handler, context, lease, search, acquire = handler_case(enabled=False)
    with pytest.raises(RetryableJobError):
        handler(context, lease)
    with pytest.raises(TerminalJobError):
        handler(context, replace(lease, user_id=uuid4()))
    search.assert_not_called()
    acquire.assert_not_called()


def test_saved_candidate_for_a_different_edition_is_rejected() -> None:
    handler, context, lease, search, acquire = handler_case()
    candidate = dict(search.return_value[0], title="Song (Live)")
    with pytest.raises(TerminalJobError):
        handler(context, replace(lease, checkpoint={"candidate": candidate}))
    acquire.assert_not_called()


@pytest.mark.parametrize(
    "candidate_id,explicit", [("123456789ac", False), (LINKED_ID, True), (LINKED_ID, None)]
)
def test_release_rejects_unlinked_or_unconfirmed_clean_variants(
    candidate_id: str, explicit: bool | None
) -> None:
    handler, context, lease, search, acquire = handler_case()
    clean = replace(downloadable_track(), explicit=False)
    candidate = dict(search.return_value[0], candidate_id=candidate_id, explicit=explicit)
    search.return_value = [candidate]
    lease = replace(lease, payload={"track": clean.document()})
    handler(context, lease)
    assert context.checkpoint.call_args.args[0]["result"] == "NO_CONFIDENT_MATCH"
    with pytest.raises(TerminalJobError, match="invalid_checkpoint"):
        handler(context, replace(lease, checkpoint={"candidate": candidate}))
    acquire.assert_not_called()


def test_old_job_without_verified_source_does_not_search_or_download() -> None:
    handler, context, lease, search, acquire = handler_case()
    legacy = downloadable_track().document()
    del legacy["verified_youtube_ids"]
    handler(context, replace(lease, payload={"track": legacy}))
    assert context.checkpoint.call_args.args[0]["reason"] == "source_recording_unverified"
    search.assert_not_called()
    acquire.assert_not_called()


def test_known_conflicting_isrc_excludes_even_a_linked_candidate() -> None:
    handler, context, lease, search, acquire = handler_case()
    track = replace(downloadable_track(), isrcs=("USAAA2600001",))
    search.return_value[0]["isrc"] = "USAAA2600002"
    handler(context, replace(lease, payload={"track": track.document()}))
    assert context.checkpoint.call_args.args[0]["result"] == "NO_CONFIDENT_MATCH"
    acquire.assert_not_called()
