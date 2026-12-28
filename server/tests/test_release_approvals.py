"""An operator can grant one exact recording to one account and artist."""

import json
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.application.release_approvals import release_grants
from autplay.runtime.settings import SettingsLoadError, load_api_settings


def test_grants_require_unambiguous_scoped_input(tmp_path: Path) -> None:
    owner, artist = uuid4(), uuid4()
    grant = {
        "owner": str(owner),
        "artist": str(artist),
        "release": str(uuid4()),
        "recording": str(uuid4()),
        "candidate": "candidate00",
        "provider": "YouTube",
        "guest": False,
        "reissue": False,
        "expires_at": "2027-01-03T08:30:00Z",
    }
    path = tmp_path / "manifest.json"
    raw = json.dumps({"version": 1, "approvals": [grant]})
    path.write_text(raw, encoding="utf-8")
    assert release_grants(path, owner, artist)[0].candidate == "candidate00"
    assert not release_grants(path, uuid4(), artist)
    assert not release_grants(path, owner, uuid4())
    for invalid in (
        raw.replace('"version": 1', '"version": true'),
        raw.replace('"guest": false', '"guest": true, "guest": false'),
        raw.replace('"guest": false', '"guest": 0'),
        raw.replace('"guest": false', '"active": true'),
        raw.replace("candidate00", "*"),
        raw.replace("YouTube", "unlisted"),
        raw.replace("08:30:00Z", "08:30:00"),
        json.dumps({"version": 1, "approvals": [grant, grant]}),
        json.dumps(
            {
                "version": 1,
                "approvals": [grant, dict(grant, artist=str(uuid4()), candidate="candidate01")],
            }
        ),
    ):
        path.write_text(invalid, encoding="utf-8")
        with pytest.raises(ValueError):
            release_grants(path, owner, artist)


def test_api_accepts_grants_only_when_enabled_outside_vault(tmp_path: Path) -> None:
    env = {
        "AUTPLAY_DATABASE_URL": "postgresql+psycopg://user:pass@localhost:5432/qa",
        "AUTPLAY_AUTH_SIGNING_SECRET": "A" * 32,
        "AUTPLAY_PUBLIC_ACCESS_SOURCE_HMAC_SECRET": "B" * 32,
        "AUTPLAY_VAULT_ROOT": str(tmp_path / "vault"),
    }
    assert load_api_settings(environ=env).artist_release_approvals_path is None
    name = "AUTPLAY_ARTIST_RELEASE_APPROVALS_PATH"
    path = tmp_path / "private" / "approvals.json"
    env[name] = str(path)
    with pytest.raises(SettingsLoadError):
        load_api_settings(environ=env)
    env.update(AUTPLAY_INTERNET_MUSIC_ENABLED="1", AUTPLAY_ARTIST_SUBSCRIPTIONS_ENABLED="1")
    assert load_api_settings(environ=env).artist_release_approvals_path == path
    for invalid in ("manifest.json", str(tmp_path / "vault" / "manifest.json")):
        with pytest.raises(SettingsLoadError):
            load_api_settings(environ={**env, name: invalid})
