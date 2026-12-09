"""PostgreSQL and Admin Web coverage of the automatic download history."""

from datetime import UTC, datetime, timedelta
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

from autplay.adapters.postgresql.automatic_download_history import (
    PAGE_SIZE,
    automatic_download_history,
)
from autplay.adapters.postgresql.models import JobRow
from autplay.application.acquisition_control import AcquisitionControlService
from autplay.application.music_preservation import PRESERVE, request_run
from autplay.application.popular_releases import POPULAR_RELEASE_JOB
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import AuthenticatedWebSession, WebActor
from autplay.entrypoints.acquisition_control_http import create_acquisition_control_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker
from starlette.testclient import TestClient


def test_history_lists_only_successful_owner_downloads(database_url: str, tmp_path: Path) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    now = datetime.now(UTC)
    cutoff = now - timedelta(days=30)
    owner, other = uuid4(), uuid4()
    preservation_job, run = uuid4(), uuid4()

    def release(title: str, when: datetime, **overrides: object) -> JobRow:
        data: dict[str, object] = {
            "user_id": owner,
            "job_type": POPULAR_RELEASE_JOB.job_type,
            "schema_version": POPULAR_RELEASE_JOB.schema_version,
            "payload": {"track": {"title": title, "artist": "Test Artist"}},
            "state": "COMPLETED",
            "completed_at": when,
            "attempt_count": 2,
            "checkpoint": {"result": "PUBLISHED"},
        }
        return JobRow(**(data | overrides))

    try:
        with sessions.begin() as session:
            session.execute(
                text("""
                    INSERT INTO account.user_account(user_id, display_name, role)
                    VALUES (:owner, 'Owner', 'OWNER'), (:other, 'Other owner', 'OWNER')
                """),
                {"owner": owner, "other": other},
            )
            session.add_all(
                [
                    release("Published <Mix>", now - timedelta(minutes=10)),
                    release("At cutoff", cutoff),
                    release("Expired track", cutoff - timedelta(microseconds=1)),
                    release("Future track", now + timedelta(hours=1)),
                    release("Reused track", now, checkpoint={"result": "ALREADY_PRESENT"}),
                    release("Unsuccessful track", now, state="FAILED"),
                    release("Pending track", now, state="RETRY_WAIT", completed_at=None),
                    release("Other owner's track", now, user_id=other),
                    release("Manual upload", now, job_type="vault.ingest"),
                    JobRow(
                        job_id=preservation_job,
                        user_id=owner,
                        job_type=PRESERVE.job_type,
                        schema_version=PRESERVE.schema_version,
                        state="COMPLETED",
                        completed_at=now - timedelta(days=1),
                        checkpoint={"downloaded": True},
                    ),
                ]
            )
            session.flush()
            request_run(session, owner, run)
            session.execute(
                text("""
                    INSERT INTO discovery.preservation_case(owner, event, document)
                    VALUES (:owner, 'yandex-case', '{"scope":"updated source"}')
                """),
                {"owner": owner},
            )
            session.execute(
                text("""
                    INSERT INTO discovery.preservation_check
                        (owner, run_id, event, document, is_new, outcome, job_id)
                    VALUES
                        (:owner, :run, 'yandex-case',
                        '{"scope":"Withdrawn edition", "title":"Saved Track",
                          "artist":"Saved Artist",
                          "url":"https://music.yandex.ru/album/1/track/1",
                          "version":"Original", "date":"2026-12-01",
                          "reason":"Withdrawn", "confidence":"confirmed"}',
                        true, 'queued', :job)
                """),
                {"owner": owner, "run": run, "job": preservation_job},
            )
            session.execute(
                text("UPDATE discovery.preservation_run SET finished_at=now() WHERE run_id=:run"),
                {"run": run},
            )
            later_run = uuid4()
            request_run(session, owner, later_run)
            session.execute(
                text("""
                    INSERT INTO discovery.preservation_check
                        (owner, run_id, event, document, is_new, outcome, job_id)
                    VALUES (:owner, :run, 'yandex-case',
                            '{"title":"Duplicate","artist":"Saved Artist"}',
                            false, 'pending', :job)
                """),
                {"owner": owner, "run": later_run, "job": preservation_job},
            )

        with sessions() as session:
            history = automatic_download_history(session, owner, now=now, page=1)
            assert [(e.title, e.artist, e.source) for e in history.entries] == [
                ("Published <Mix>", "Test Artist", "release_watcher"),
                ("Saved Track", "Saved Artist", "yandex_music"),
                ("At cutoff", "Test Artist", "release_watcher"),
            ]
            assert not history.has_older

        actor = WebActor(uuid4(), owner, uuid4(), AccountRole.OWNER, 0)
        origin = "http://127.0.0.1:8787"
        web = Mock()
        web.authenticate_safe_get.return_value = AuthenticatedWebSession(actor, b"x" * 32)
        app = FastAPI()
        app.include_router(
            create_acquisition_control_router(
                web=web,
                acquisition=AcquisitionControlService(tmp_path / "spool"),
                renderer=AdminTemplateRenderer(),
                origin=origin,
                preservation_sessions=sessions,
            )
        )
        with TestClient(app, base_url=origin) as client:
            response = client.get("/admin/acquisition?lang=ru&history_page=invalid")
            assert response.status_code == 200
            history_section = response.text.split('id="automatic-download-history"', 1)[1]
            html = history_section.split("</section>", 1)[0]
            assert "История автоматических загрузок" in html
            assert html.index("Published &lt;Mix&gt;") < html.index("Saved Track")
            assert "Release Watcher" in html and "Яндекс.Музыка" in html
            assert "Saved Artist" in html and "Manual upload" not in html
            assert "Duplicate" not in html

            with sessions.begin() as session:
                for index in range(PAGE_SIZE):
                    end = now - timedelta(days=2, seconds=index)
                    session.add(release(f"History {index}", end))
            first = client.get("/admin/acquisition?lang=en")
            assert first.status_code == 200
            assert "?lang=en&amp;history_page=2#automatic-download-history" in first.text
            assert "History 99" not in first.text
            second = client.get("/admin/acquisition?lang=en&history_page=2")
            assert second.status_code == 200
            assert "History 99" in second.text and "Published &lt;Mix&gt;" not in second.text
    finally:
        engine.dispose()
