from __future__ import annotations

from datetime import UTC, datetime, timedelta

import pytest
from autplay.runtime.api_diagnostics import REASONS, STAGES, ApiDiagnostic
from autplay.runtime.metrics import ApiMetricPoint
from autplay.web.presentation import api_traffic_context
from autplay.web.renderer import AdminTemplateRenderer

_START = datetime(2026, 12, 21, 21, 59, tzinfo=UTC)


def _render(*points: ApiMetricPoint, locale: str = "en", missing: int = 0) -> str:
    return AdminTemplateRenderer().render(
        "dashboard_api.html",
        locale=locale,
        context={
            "api_traffic": api_traffic_context(points, locale=locale),
            "api_traffic_missing_peers": missing,
        },
    )


def test_combines_counts_across_minutes_but_keeps_latest_second_and_longest_request() -> None:
    earlier = ApiMetricPoint(
        _START,
        1000,
        0,
        10.0,
        (
            ApiDiagnostic("complete", "device_limit", 409, 999, 57, 351),
            ApiDiagnostic("complete", "conflict", 409, 1, 58, 60),
        ),
    )
    later = ApiMetricPoint(
        _START + timedelta(minutes=1),
        4,
        1,
        20.0,
        (
            ApiDiagnostic("complete", "device_limit", 409, 2, 1, 17),
            ApiDiagnostic("complete", "conflict", 400, 1, 3, 42),
            ApiDiagnostic("sync", "unavailable", 503, 1, 8, 866),
        ),
    )
    html = _render(earlier, later, locale="ru")
    assert html.index("data-api-traffic") < html.index("data-api-diagnostics")
    assert "Подключения и ошибки" in html
    panel = html.split("data-api-diagnostics", 1)[1]
    summary = panel.split("<details", 1)[0]
    assert "Синхронизация" in summary.split("Самая частая ошибка")[0]
    assert "Достигнут лимит устройств" in summary.split("Самая частая ошибка")[1]
    assert panel.count('data-api-stage="complete"') == 3
    assert panel.count('data-api-status="409"') == 2
    row = panel.split('data-api-reason="device_limit"', 1)[1].split("</tr>", 1)[0]
    assert "1\u00a0001" in row and ">351</td>" in row
    assert 'datetime="2026-12-21T22:00:01+00:00" data-local-time="seconds"' in row
    assert "21 дек. 2026, 22:00:01 UTC" in row


def test_login_probe_is_separate_from_failures_and_successful_stages() -> None:
    html = _render(
        ApiMetricPoint(
            _START,
            12,
            0,
            12.0,
            (
                ApiDiagnostic("login", "login_probe", 403, 7, 45, 50),
                ApiDiagnostic("register", "ok", 200, 1, 49, 21),
                ApiDiagnostic("register", "ok", 201, 2, 50, 25),
                ApiDiagnostic("complete", "ok", 200, 2, 51, 22),
            ),
        )
    )
    assert "Latest error" not in html and "Most frequent error" not in html
    assert "HTTP 403 \N{MULTIPLICATION SIGN} 7" in html and "can precede registration" in html
    summary = html.split("data-api-successes", 1)[1].split("</p>", 1)[0]
    assert "Registration 3" in summary and "Connection completion 2" in summary
    assert "Sign-in" not in summary


@pytest.mark.parametrize("reason", ["disconnect", "server"])
def test_interrupted_response_is_not_a_success_even_after_200(reason: str) -> None:
    html = _render(
        ApiMetricPoint(_START, 1, 0, 5.0, (ApiDiagnostic("login", reason, 200, 1, 3, 5),))
    )
    assert "Latest error" in html and 'data-api-status="200"' in html
    assert "data-api-successes" not in html


def test_partial_or_empty_windows_do_not_imply_a_healthy_connection() -> None:
    empty = _render(ApiMetricPoint(_START, 0, 0, None))
    assert "No connection stages or errors" in empty and "DNS or TLS" in empty
    assert "data-api-successes" not in empty and "Latest error" not in empty
    partial = _render(ApiMetricPoint(_START, 8, 0, 2.0, diagnostics_available=False), missing=1)
    assert "data is incomplete" in partial and "sources are unavailable" in partial
    assert "data-api-successes" not in partial
    omitted = _render(ApiMetricPoint(_START, 4, 0, 1.0, omitted=4))
    assert "Requests omitted — 4" in omitted


def test_table_is_bounded_and_unknown_labels_never_reach_the_admin_page() -> None:
    groups = tuple(ApiDiagnostic("search", "client", 400 + n, 1, n, 5) for n in range(40))
    unknown = (
        ApiDiagnostic("unknown/private-path", "client", 404, 1, 40, 4),
        ApiDiagnostic("login", "private-reason", 403, 1, 41, 5),
    )
    html = _render(ApiMetricPoint(_START, 42, 0, 5.0, groups + unknown))
    assert "private-path" not in html and "private-reason" not in html
    assert "Requests omitted — 2" in html
    assert html.count("data-api-status=") == 32
    assert "Additional groups outside this table — 8" in html
    assert 'data-api-status="439"' in html


@pytest.mark.parametrize("locale", ["en", "ru"])
def test_both_catalogs_cover_the_complete_diagnostic_vocabulary(locale: str) -> None:
    stages = tuple(ApiDiagnostic(stage, "forbidden", 403, 1, 1, 50) for stage in sorted(STAGES))
    html = _render(ApiMetricPoint(_START, len(stages), 0, 5.0, stages), locale=locale)
    for stage in STAGES:
        assert f'data-api-stage="{stage}"' in html
    reasons = tuple(
        ApiDiagnostic("login", reason, 200 if reason == "ok" else 403, 1, 2, 60)
        for reason in sorted(REASONS)
    )
    html = _render(ApiMetricPoint(_START, len(reasons), 0, 5.0, reasons), locale=locale)
    for reason in REASONS:
        assert f'data-api-reason="{reason}"' in html
