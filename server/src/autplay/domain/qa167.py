"""QA167 fold 0. Keep model evidence separate from descriptive tags and listener feedback."""

import hashlib
import json
import math
import re
from pathlib import Path
from typing import Any
from uuid import UUID

MODEL = "335486f052b77ba35fdf8ebe6997ba8d9687a3371dacd77b741573c2cfbe49cc"
CONFIRM = "ba90fd9697d95a0e3bc29df9e23d544fcebd329d79ffc3ebd1453d61ae41897c"
THRESHOLDS = "c58e0570192aef62307417bc1b1755b61ee4bf85577fef3ac7d46168114297aa"
REMOVABLE = frozenset({"calm+genre:electronic", "dance+genre:electronic"})
_rows = [
    line.split("\t")
    for line in Path(__file__)
    .with_name("labels")
    .joinpath("autplay-qa167-waves.tsv")
    .read_text("utf-8")
    .splitlines()
]
AXES = tuple(_rows[0][1:])
TERMS = {name: frozenset(terms) for name, *terms in _rows[1:]}
_genre_ids = {
    "g.ambient": "tag:ambient",
    "g.classical": "classical",
    "g.country": "tag:country",
    "g.electronic": "electronic",
    "g.hiphop": "hip_hop",
    "g.latin": "tag:latin",
    "g.metal": "tag:metal",
    "g.pop": "pop",
    "g.reggae": "tag:reggae",
    "g.rock": "rock",
}
_genres = frozenset(_genre_ids.values())
_model_ids = {axis: axis for axis in AXES if axis not in _genres and axis != "sound_electronic"}
_model_ids.update({"electronic": "sound_electronic", **_genre_ids})
_sha = re.compile("[0-9a-f]{64}")


def _strings(items: object, allowed: set[str] | frozenset[str]) -> set[str]:
    if (
        not isinstance(items, list)
        or len(items) > len(allowed)
        or not all(isinstance(x, str) and x in allowed for x in items)
        or len(set(items)) != len(items)
    ):
        raise ValueError("Invalid QA167 labels")
    return set(items)


def _identity(value: object) -> str:
    if not isinstance(value, str) or str(UUID(value)) != value:
        raise ValueError("Invalid QA167 identity")
    return value


def verified_score(score: dict[str, Any]) -> dict[str, Any]:
    """Verify a local inference result before the caller matches it to *live* Vault bytes."""
    digest = score["input_sha256"]
    mode = score.get("analysis_mode", "full")
    if (
        score["manifest_sha256"] != MODEL
        or not _sha.fullmatch(digest)
        or mode not in ("full", "segmented")
    ):
        raise ValueError("Wrong QA167 model or input")
    priority = score["profiles"]["priority"]
    confirmed = score["confirmed"]
    if confirmed["profile"] != "priority" or confirmed["input_sha256"] != digest:
        raise ValueError("Mismatched QA167 confirmation")
    scores, thresholds = priority["scores"], priority["thresholds"]
    for values in (scores, thresholds):
        if (
            not isinstance(values, dict)
            or values.keys() != _model_ids.keys()
            or not all(
                type(x) in (float, int) and math.isfinite(x) and 0 <= x <= 1
                for x in values.values()
            )
        ):
            raise ValueError("Invalid QA167 score vector")
    fingerprint = hashlib.sha256(
        json.dumps(thresholds, sort_keys=True, separators=(",", ":")).encode()
    ).hexdigest()
    if fingerprint != THRESHOLDS:
        raise ValueError("Unexpected QA167 thresholds")
    labels = _strings(priority["tags"], set(_model_ids))
    if labels != {k for k in _model_ids if scores[k] >= thresholds[k]}:
        raise ValueError("Inconsistent QA167 decision")
    axes = {_model_ids[name] for name in labels}
    expected = {key for key, terms in TERMS.items() if terms <= axes}
    removed = _strings(confirmed["removed"], REMOVABLE)
    if (
        not removed <= expected
        or _strings(priority["waves"], set(TERMS)) != expected
        or _strings(confirmed["waves"], set(TERMS)) != expected - removed
    ):
        raise ValueError("Inconsistent QA167 directions")
    return {
        "recording_id": _identity(score["recording_id"]),
        "audio_variant_id": _identity(score["variant_id"]),
        "input_sha256": digest,
        "model_sha256": MODEL,
        "analysis_mode": mode,
        "tags": [axis for axis in AXES if axis in axes],
        "waves": [key for key in TERMS if key in expected - removed],
    }


def projected_qa167(document: dict[str, Any]) -> dict[str, Any] | None:
    """Never infer a cleared tag, leak the audio hash, or rebuild a vetoed intersection."""
    sidecar = document.get("qa167_v1")
    if not isinstance(sidecar, dict) or sidecar.get("model_sha256") != MODEL:
        return None
    try:
        recording = _identity(sidecar["recording_id"])
        variant = _identity(sidecar["audio_variant_id"])
        if (
            document.get("audio_variant_id") not in (None, variant)
            or not _sha.fullmatch(sidecar["input_sha256"])
            or sidecar["analysis_mode"] not in ("full", "segmented")
        ):
            return None
        tags = _strings(sidecar["tags"], set(AXES))
        waves = _strings(sidecar["waves"], set(TERMS))
        expected = {k for k, terms in TERMS.items() if terms <= tags}
        if not waves <= expected or not expected - waves <= REMOVABLE:
            return None
        for field, blocked in (("genres", _genres), ("moods", set(AXES) - _genres)):
            proof = document.get("provenance", {}).get(field, {})
            if proof.get("locked") or proof.get("source") == "USER":
                tags.difference_update(blocked)
        if not tags:
            return None
        return {
            "recording_id": recording,
            "audio_variant_id": variant,
            "model_sha256": MODEL,
            "analysis_mode": sidecar["analysis_mode"],
            "tags": [t for t in AXES if t in tags],
            "waves": [k for k, terms in TERMS.items() if k in waves and terms <= tags],
        }
    except ValueError, KeyError, TypeError, AttributeError:
        return None
