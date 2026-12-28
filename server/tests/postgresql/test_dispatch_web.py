"""Only the dispatch readings expire and refresh. No quota edit is submitted."""

import re
from unittest.mock import patch

from autplay.adapters.postgresql.dispatch_limits import read_control
from autplay.runtime.dispatch_host import Watchdog
from sqlalchemy.exc import OperationalError
from sqlalchemy.exc import TimeoutError as PoolTimeout

from .test_dispatch_control import SimulatedGroups, configure, request_dynamic
from .test_resource_policy import PolicyHarness
from .test_resource_policy import policy as policy
from .test_resource_policy_web import _client

_PAGE = "/admin/quotas?lang=ru"
_FRAGMENT = _PAGE + "&fragment=dispatch"


def test_dispatch_readings_expiry_outage_and_return(policy: PolicyHarness) -> None:
    configure(policy)
    watch = Watchdog(policy.sessions, SimulatedGroups())
    try:
        assert watch.tick() == "B"
        with _client(policy) as browser:
            first = browser.get(_PAGE)
            assert first.status_code == 200 and "data-dispatch-refresh" in first.text
            assert "dispatch-status-v1.js" in first.text and "csrf_token" in first.text
            request_dynamic(policy)
            assert watch.tick() == "C"
            with policy.sessions.begin() as s:
                control = read_control(s)
                assert control
                now = control.now
                control.row.snapshot = {
                    **control.row.snapshot,
                    "sample": now - 41,
                    "evaluated": now - 41,
                    "deadline": now + 19,
                }
            dynamic = browser.get(_FRAGMENT)
            assert dynamic.status_code == 200 and "max CPU" in dynamic.text
            assert dynamic.headers["cache-control"] == "no-store"
            assert "csrf_token" not in dynamic.text and "<form" not in dynamic.text
            ttl = re.search(r'data-dispatch-ttl="(\d+)"', dynamic.text)
            assert ttl and 0 < int(ttl[1]) <= 9000
            with policy.sessions.begin() as s:
                control = read_control(s)
                assert control
                control.row.snapshot = {
                    **control.row.snapshot,
                    "sample": now - 61,
                    "evaluated": now - 61,
                    "deadline": now - 1,
                }
            expired = browser.get(_FRAGMENT)
            assert "expired" in expired.text and "Свежих измерений нет" in expired.text
            assert "<dd>partial</dd>" in expired.text
            assert watch.tick() == "B"
            fallback = browser.get(_FRAGMENT)
            assert "<dd>C</dd>" in fallback.text and "<dd>B</dd>" in fallback.text
            assert "max CPU" not in fallback.text
            with policy.sessions.begin() as s:
                control = read_control(s)
                assert control
                control.row.snapshot = {**control.row.snapshot, "checked": control.now - 16}
            missing = browser.get(_FRAGMENT)
            assert "unconfirmed" in missing.text and " CPU · " not in missing.text
            for source, method, error in (
                (policy.service, "editor", OperationalError("private", {}, RuntimeError("db"))),
                (policy.web, "authenticate_safe_get", PoolTimeout("private")),
            ):
                with patch.object(source, method, side_effect=error):
                    unavailable = browser.get(_FRAGMENT)
                    assert unavailable.status_code == 503
                    assert unavailable.headers["retry-after"] == "5"
                    assert "private" not in unavailable.text
                    assert "data-dispatch-ttl" not in unavailable.text
            assert watch.tick() == "B"
            request_dynamic(policy)
            assert watch.tick() == "C"
            recovered = browser.get(_FRAGMENT)
            assert "max CPU" in recovered.text and "Свежих измерений нет" not in recovered.text
            browser.cookies.clear()
            assert browser.get(_FRAGMENT, follow_redirects=False).status_code == 303
    finally:
        watch.close()
