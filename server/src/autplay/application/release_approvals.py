"""Read the operator's per-recording grants. Public catalogue metadata never grants rights."""

import json
from pathlib import Path
from typing import Literal
from uuid import UUID

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, StrictBool, field_validator

_MAX_BYTES = 2 * 1024 * 1024


class ReleaseGrant(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    owner: UUID
    artist: UUID
    release: UUID
    recording: UUID
    provider: Literal["YouTube"]
    candidate: str = Field(pattern=r"^[a-zA-Z0-9_-]{11}$")
    guest: StrictBool
    reissue: StrictBool
    expires_at: AwareDatetime

    @field_validator("expires_at", mode="before")
    @classmethod
    def _time(cls, value: object) -> str:
        if not isinstance(value, str) or "T" not in value:
            raise ValueError("invalid expiry")
        return value


def _unique_pairs(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate key")
    return result


def release_grants(path: Path, owner: UUID, artist: UUID) -> list[ReleaseGrant]:
    """Fail closed on ambiguous rows. One recording has one source across joint releases."""
    if path.is_symlink() or not path.is_file():
        raise ValueError("unavailable approvals")
    with path.open("rb") as stream:
        raw = stream.read(_MAX_BYTES + 1)
    if len(raw) > _MAX_BYTES:
        raise ValueError("approvals too large")
    doc = json.loads(raw, object_pairs_hook=_unique_pairs)
    if (
        not isinstance(doc, dict)
        or set(doc) != {"version", "approvals"}
        or type(doc["version"]) is not int
        or doc["version"] != 1
        or not isinstance(doc["approvals"], list)
    ):
        raise ValueError("unexpected approvals format")

    seen: set[tuple[UUID, UUID, UUID]] = set()
    candidates: dict[UUID, str] = {}
    approvals = []
    for item in doc["approvals"]:
        grant = ReleaseGrant.model_validate(item)
        if grant.owner != owner:
            continue
        key = (grant.artist, grant.release, grant.recording)
        if (
            key in seen
            or candidates.setdefault(grant.recording, grant.candidate) != grant.candidate
        ):
            raise ValueError("ambiguous approval")
        seen.add(key)
        if grant.artist == artist:
            approvals.append(grant)
    return approvals
