"""Real browser credentials, account boundaries and the subscription publication ledger."""

from __future__ import annotations

import re
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.admin_commands import SqlAlchemyAdminCommandRepository
from autplay.adapters.postgresql.admin_views_runtime import SqlAlchemyAdminViewService
from autplay.adapters.postgresql.models import (
    AuditEventRow,
    FollowAdditionRow,
    InternetAcquisitionRow,
    InternetSearchRow,
    JobRow,
    LibraryEntryRow,
    UserAccountRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.application.admin_commands import AdminCommandService
from autplay.application.follow_admin import FollowAdmin
from autplay.application.follow_policy import FollowPolicy, load_policy, record_follow_addition
from autplay.application.music_account_reset import MusicAccountReset
from autplay.application.web_admin import WebAdminService
from autplay.domain.web_admin import WebActor
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from psycopg import Connection
from sqlalchemy import select
from starlette.testclient import TestClient

from .test_resource_admission_runtime import AdmissionHarness, admission
from .test_subscription_release import _approval
from .test_web_admin_m6 import _seed_owner

__all__ = ["admission"]
_ORIGIN = "https://admin.test"
_PATH = "/admin/artist-releases"


def _credentials(admission: AdmissionHarness, owner: UUID) -> tuple[WebAdminService, WebActor, str]:
    web = WebAdminService(SqlAlchemyWebAdminUnitOfWorkFactory(admission.sessions))
    login = web.login(web.begin_login(), web.issue_invitation(owner).bearer, owner.bytes * 2)
    return web, login.actor, login.bearer.decode()


def _client(
    admission: AdmissionHarness, web: WebAdminService, *, enabled: bool = True
) -> TestClient:
    sessions = admission.sessions
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=SqlAlchemyAdminViewService(sessions),
            commands=AdminCommandService(SqlAlchemyAdminCommandRepository(sessions)),
            renderer=AdminTemplateRenderer(),
            origin=_ORIGIN,
            source_secret=b"s" * 32,
            follow_admin=FollowAdmin(sessions, configured=False) if enabled else None,
        )
    )
    return TestClient(app, base_url=_ORIGIN, follow_redirects=False, headers={"Origin": _ORIGIN})


def _form(client: TestClient) -> dict[str, str]:
    page = client.get(_PATH)
    assert page.status_code == 200
    return dict(re.findall(r'type="hidden" name="([^"]+)" value="([^"]+)"', page.text)) | {
        "enabled": "on",
        "include_guests": "on",
        "include_reissues": "off",
        "provider": "YouTube",
    }


def test_follow_admin_form(
    admission: AdmissionHarness, database_connection: Connection[object]
) -> None:
    owner, _ = _seed_owner(database_connection)
    web, _, bearer = _credentials(admission, owner)
    with _client(admission, web, enabled=False) as client:
        client.cookies.set("__Host-autplay_admin", bearer)
        assert _PATH not in client.get("/admin/music").text
        assert client.get(_PATH).status_code == 404
        assert client.post(_PATH).status_code == 404
    with _client(admission, web) as client:
        assert client.get(_PATH).status_code == 303
        client.cookies.set("__Host-autplay_admin", bearer)
        assert _PATH in client.get("/admin/music").text
        page = client.get(_PATH + "?lang=ru")
        assert "Автопополнение выключено" in page.text
        assert "Источник разрешений не настроен" in page.text
        assert "no-store" in page.headers["cache-control"]
        assert "Automatic additions off" in client.get(_PATH).text
        stale, valid = _form(client), _form(client)
        for bad in ({"csrf_token": "bad"}, {"user_id": str(uuid4())}):
            assert client.post(_PATH, data=valid | bad).status_code == 403
        assert (
            client.post(_PATH, data=valid, headers={"Origin": "https://other.invalid"}).status_code
            == 403
        )
        assert client.post(_PATH, data=valid | {"enabled": "true"}).status_code == 422
        assert client.post(_PATH, data=valid | {"provider": "other"}).status_code == 422
        with admission.sessions() as s:
            assert load_policy(s, owner) == FollowPolicy()
        for _ in range(2):
            saved = client.post(_PATH, data=valid)
            assert saved.status_code == 200 and "Settings saved" in saved.text
        assert client.post(_PATH, data=valid | {"enabled": "off"}).status_code == 409
        assert client.post(_PATH, data=stale).status_code == 409
        with admission.sessions() as s:
            assert load_policy(s, owner) == FollowPolicy(True, True, False, 1, "YouTube")
            changes = s.scalars(
                select(AuditEventRow).where(AuditEventRow.action == "web.follow_policy_changed")
            ).all()
            assert len(changes) == 1
            assert changes[0].metadata_sanitized == {"revision": 1, "enabled": True}


@pytest.mark.parametrize("manual", [False, True])
def test_follow_admin_disables_existing_work(
    admission: AdmissionHarness, database_connection: Connection[object], manual: bool
) -> None:
    owner, _ = _seed_owner(database_connection)
    actor = admission.actor(owner)
    service, first, second = _approval(admission, actor)
    service.select_followed(actor, first)
    service.select_followed(actor, second)
    if manual:
        service.select(actor, first.search, first.candidate)
    _, operator, _ = _credentials(admission, owner)
    FollowAdmin(admission.sessions, configured=True).save(
        operator, uuid4(), b"b" * 32, FollowPolicy(revision=1, provider="YouTube")
    )
    with admission.sessions() as s:
        job = s.scalars(select(JobRow)).one()
        assert job.state == ("QUEUED" if manual else "CANCELLED")
        assert not load_policy(s, owner).enabled


def _publish(admission: AdmissionHarness, owner: UUID, titles: list[str], now: datetime) -> None:
    actor = admission.actor(owner)
    with admission.sessions.begin() as s:
        search_id, job_id = uuid4(), uuid4()
        s.add(
            InternetSearchRow(
                search_id=search_id,
                user_id=owner,
                query="Music",
                candidates=[],
                snapshot_sha256=b"s" * 32,
                expires_at=now + timedelta(hours=1),
            )
        )
        s.add(
            JobRow(
                job_id=job_id,
                user_id=owner,
                job_type="music.internet.acquire",
                schema_version=1,
                state="COMPLETED",
                completed_at=now,
            )
        )
        s.flush()
        for index, title in enumerate(titles):
            ref, request = uuid4(), uuid4()
            s.add(UserTrackRefRow(user_track_ref_id=ref, user_id=owner))
            s.flush()
            s.add(
                LibraryEntryRow(
                    user_id=owner,
                    user_track_ref_id=ref,
                    source="SEARCH",
                    availability_status="VAULT",
                    removed_at=now if title == "removed" else None,
                )
            )
            s.add(
                InternetAcquisitionRow(
                    acquisition_id=request,
                    user_id=owner,
                    device_id=actor.device_id,
                    user_track_ref_id=ref,
                    job_id=job_id,
                    search_id=search_id,
                    candidate_id=str(index),
                    state="FAILED" if title == "failed" else "READY",
                    selected_snapshot={
                        "provider": "YouTube",
                        "title": title,
                        "artist": "<script>test</script>",
                        "internal": "private-content",
                    },
                )
            )
            s.flush()
            if title == "manual":
                continue
            at = now - timedelta(minutes=index + 1)
            if title in ("old", "future"):
                at = now + timedelta(days=1 if title == "future" else -8)
            for _ in range(2):
                record_follow_addition(
                    s, user_id=owner, request_id=request, track_id=ref, added_at=at
                )


def test_follow_admin_history(
    admission: AdmissionHarness, database_connection: Connection[object]
) -> None:
    owner, _ = _seed_owner(database_connection)
    with admission.sessions.begin() as s:
        other = uuid4()
        s.add(UserAccountRow(user_id=other, display_name="Other", role="ADMIN"))
    now = datetime.now(UTC)
    _publish(admission, other, ["not-yours"], now)
    _publish(
        admission,
        owner,
        ["future", "removed", "failed", "manual"]
        + [f"New song {i:02}" for i in range(52)]
        + ["old"],
        now,
    )
    web, _, bearer = _credentials(admission, owner)
    with admission.sessions() as s:
        foreign = s.scalars(
            select(FollowAdditionRow.request_id).where(FollowAdditionRow.user_id == other)
        ).one()
    with _client(admission, web) as client:
        client.cookies.set("__Host-autplay_admin", bearer)
        assert client.get(_PATH + "?before=invalid").status_code == 400
        assert "The list has changed" in client.get(_PATH + f"?before={foreign}").text
        first = client.get(_PATH).text
        assert "New song 00" in first and "New song 49" in first and "New song 50" not in first
        cursor = re.search(r"&amp;before=([a-f0-9-]+)#history", first)
        assert cursor
        last = client.get(_PATH + f"?before={cursor[1]}").text
        assert "New song 50" in last and "New song 51" in last and "New song 49" not in last
        assert "data-local-time" in first and "&lt;script&gt;test&lt;/script&gt;" in first
        assert (first + last).count('class="pill pill-good"') == 52
        for hidden in (
            "not-yours",
            "private-content",
            "<script>test",
            ">old<",
            ">manual<",
            ">removed<",
            ">future<",
            ">failed<",
        ):
            assert hidden not in first + last
    _, _, other_bearer = _credentials(admission, other)
    with _client(admission, web) as client:
        client.cookies.set("__Host-autplay_admin", other_bearer)
        own = client.get(_PATH).text
        assert "not-yours" in own and "New song" not in own
    MusicAccountReset(admission.sessions).start(admission.actor(owner), uuid4(), None)
    with admission.sessions() as s:
        assert s.scalars(select(FollowAdditionRow.request_id)).all() == [foreign]
