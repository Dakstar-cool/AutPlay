"""Opt-in peer of WaveAnswerSonaTest. Pytest supplies a fresh migrated DB.

Only the child process pipes carry the synthetic sessions and HTTP messages.
The real Sona ASGI application runs in process without opening a listening port.
"""

import json
import sys
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from uuid import uuid4

from autplay.adapters.postgresql.models import (
    LibraryEntryRow,
    UserTrackRefRow,
    WaveAnswerReceiptRow,
    WaveAnswerRow,
)
from autplay.adapters.security.tokens import Hs256AccessTokenCodec
from autplay.application.auth import AuthService
from autplay.application.music_account_reset import MusicAccountReset, music_reset_journal_epoch
from autplay.domain.auth import Principal
from fastapi import FastAPI
from fastapi.testclient import TestClient
from sqlalchemy import select, text

from .test_auth_api import AUTH_SECRET, auth_http_runtime
from .test_resource_admission_runtime import AdmissionHarness, admission
from .test_wave_answer_authority import _library
from .test_wave_answers import _bind

__all__ = ["admission", "auth_http_runtime"]


def _send(**values: object) -> None:
    print("WAVE " + json.dumps(values), flush=True)


def test_android_peer(
    auth_http_runtime: tuple[FastAPI, AuthService], admission: AdmissionHarness
) -> None:
    app, auth = auth_http_runtime
    one, recording, ref = _library(admission)
    two, other = admission.actor(one.user_id), admission.actor()
    codec = Hs256AccessTokenCodec(
        AUTH_SECRET, issuer="autplay-p03-test", audience="autplay-p03-client"
    )

    def phone(actor: Principal) -> dict[str, str]:
        now = datetime.now(UTC)
        token = codec.issue(
            actor, token_id=uuid4(), issued_at=now, expires_at=now + timedelta(minutes=5)
        )
        return {
            "owner": str(actor.user_id),
            "device": str(actor.device_id),
            "session": str(actor.session_id),
            "epoch": str(_bind(admission, actor)),
            "access": token,
        }

    with TestClient(app, base_url="https://127.0.0.1", follow_redirects=False) as client:
        _send(recording=str(recording), one=phone(one), two=phone(two), other=phone(other))
        for line in sys.stdin:
            message = json.loads(line)
            if message == "exclude":
                with admission.sessions.begin() as s:
                    s.execute(
                        text(
                            "INSERT INTO library.user_track_preference"
                            "(user_track_ref_id, preference) VALUES (:ref,'DISLIKED')"
                        ),
                        {"ref": ref},
                    )
                _send(done=True)
            elif message == "logout":
                auth.logout(two)
                _send(done=True)
            elif message == "reset":
                reset = MusicAccountReset(admission.sessions)
                operation = uuid4()
                reset.start(one, operation, None)
                epoch = music_reset_journal_epoch(operation, one.device_id)
                reset.acknowledge(replace(one, pending_music_reset_id=operation), operation, epoch)
                with admission.sessions.begin() as s:
                    assert not s.scalar(select(WaveAnswerRow))
                    assert not s.scalar(select(WaveAnswerReceiptRow))
                    track = s.get_one(UserTrackRefRow, ref)
                    track.deleted_at = None
                    track.row_version += 1
                    s.add(
                        LibraryEntryRow(
                            user_id=one.user_id,
                            user_track_ref_id=ref,
                            source="LOCAL",
                            availability_status="LOCAL",
                        )
                    )
                _send(epoch=str(epoch))
            else:
                assert message["path"] in {
                    "/api/v1/wave-answers/v1" + suffix
                    for suffix in ("", "/read", "/write", "/page")
                }
                response = client.request(
                    message["method"],
                    message["path"],
                    headers=message["headers"],
                    content=message.get("body"),
                )
                assert "no-store" in response.headers["cache-control"]
                _send(
                    code=response.status_code,
                    headers=dict(response.headers),
                    body=response.text,
                )
