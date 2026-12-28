"""Shared, deterministic Voice exclusion fixtures. No device or server clock participates."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any, cast
from unittest.mock import MagicMock, Mock
from uuid import UUID, uuid4, uuid5

import pytest
from autplay.application.portable_account import PortableAccountService
from autplay.application.portable_account_data import (
    ARTIST_EXCLUSION,
    PortableAccountDataService,
    _merge_exclusion,
    validate_portable_record,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.portable_account_http import create_portable_account_router
from autplay.runtime.http import install_error_handlers
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

ROOT = Path(__file__).resolve().parents[2]
EXAMPLES = json.loads(
    (ROOT / "contracts/portable-account/v1/artist-exclusions.examples.json").read_text(
        encoding="utf-8"
    )
)


def _document(counter: int, excluded: bool) -> dict[str, Any]:
    return {
        "version": 1,
        "artist_id": EXAMPLES["artist_id"],
        "counter": counter,
        "excluded": excluded,
    }


def _record(document: dict[str, Any]) -> dict[str, Any]:
    return {"record_id": EXAMPLES["record_id"], "kind": ARTIST_EXCLUSION, "document": document}


def test_exclusion_identity_and_merge_vectors() -> None:
    owner = UUID(EXAMPLES["account_id"])
    key = "artist-exclusion:" + EXAMPLES["artist_id"]
    for case in EXAMPLES["cases"]:
        old, new, winner = (_document(*case[k]) for k in ("old", "incoming", "winner"))
        identifier, _, validated, _ = validate_portable_record(_record(new))
        assert identifier == uuid5(owner, key)
        assert _merge_exclusion(old, validated) == _merge_exclusion(validated, old) == winner
        assert _merge_exclusion(winner, new) == winner


@pytest.mark.parametrize(
    "change",
    [
        {"artist_id": "tag:local"},
        {"artist_id": EXAMPLES["artist_id"].upper()},
        {"artist_id": "mb:" + str(UUID(int=0))},
        {"counter": 0},
        {"counter": True},
        {"counter": 1.5},
        {"counter": 9_007_199_254_740_992},
        {"excluded": 1},
        {"updated_at_ms": 0},
        {"name": "untrusted"},
        {"version": 2},
    ],
)
def test_invalid_exclusion_is_rejected(change: dict[str, Any]) -> None:
    with pytest.raises(ValueError):
        validate_portable_record(_record(_document(1, True) | change))


def test_legacy_pages_advertise_exclusions_even_when_uploads_are_disabled(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    actor = Principal(UUID(EXAMPLES["account_id"]), uuid4(), uuid4(), AccountRole.USER)

    def authenticated(request: Request) -> None:
        request.state.principal = actor

    get = Mock(return_value={"account_id": str(actor.user_id), "records": [], "cursor": None})
    monkeypatch.setattr(PortableAccountDataService, "get", get)
    app = FastAPI()
    app.include_router(
        create_portable_account_router(
            cast(PortableAccountService, Mock()),
            authenticated=authenticated,
            exclusion_writes=False,
        )
    )
    client = TestClient(app)
    for source in ("records", "artist_preferences", "artist_exclusions"):
        response = client.get("/portable-accounts/records", params={"source": source})
        assert response.status_code == 200
        assert response.headers["X-AutPlay-Artist-Exclusions"] == "1"
        assert "X-AutPlay-Artist-Exclusions-Reset" not in response.headers
        assert get.call_args.args[:2] == (actor, source)
        assert response.json() == get.return_value
    data = PortableAccountDataService(Mock(), exclusion_writes=False)
    with pytest.raises(ValueError, match="read only"):
        data.put(
            actor, {"account_id": str(actor.user_id), "records": [_record(_document(1, True))]}
        )


def test_exclusion_http_carries_the_generation_observed_before_post(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    generation = uuid4()
    actor = Principal(
        UUID(EXAMPLES["account_id"]), uuid4(), uuid4(), AccountRole.USER, music_reset_id=generation
    )

    def authenticated(request: Request) -> None:
        request.state.principal = actor

    body = {"account_id": str(actor.user_id), "records": [_record(_document(1, True))]}
    get = Mock(return_value={"account_id": body["account_id"], "records": [], "cursor": None})
    monkeypatch.setattr(PortableAccountDataService, "get", get)
    monkeypatch.setattr(PortableAccountDataService, "_owner", Mock(return_value=generation))
    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_portable_account_router(
            cast(PortableAccountService, MagicMock()), authenticated=authenticated
        )
    )
    client = TestClient(app)
    path = "/portable-accounts/records"
    header = "X-AutPlay-Artist-Exclusions-Reset"
    for source in ("records", "artist_preferences", "artist_exclusions"):
        response = client.get(path, params={"source": source})
        assert response.headers["X-AutPlay-Artist-Exclusions"] == "1"
        assert response.headers[header] == str(generation)
    invalid: list[list[tuple[str, str]]] = [
        [],
        [(header, str(uuid4()))],
        [(header, str(generation))] * 2,
    ]
    for headers in invalid:
        rejected = client.post(path, headers=headers, json=body)
        assert rejected.status_code == 409
        assert rejected.json()["error"]["code"] == "account_music_reset_required"
    put = Mock(return_value={"accepted": [EXAMPLES["record_id"]]})
    monkeypatch.setattr(PortableAccountDataService, "put", put)
    assert client.post(path, headers={header: str(generation)}, json=body).status_code == 200
    put.assert_called_once_with(actor, body, exclusion_reset=str(generation))
