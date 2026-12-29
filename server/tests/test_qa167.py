"""Model labels are separate from listener feedback and preserve confirmed intersections."""

import hashlib
import json
from typing import Any
from uuid import uuid4

import pytest
from autplay.domain import qa167


def score(monkeypatch: pytest.MonkeyPatch) -> dict[str, Any]:
    thresholds = dict.fromkeys(qa167._model_ids, 0.5)
    fingerprint = hashlib.sha256(
        json.dumps(thresholds, sort_keys=True, separators=(",", ":")).encode()
    ).hexdigest()
    monkeypatch.setattr(qa167, "THRESHOLDS", fingerprint)
    tags = ["calm", "electronic", "g.electronic", "g.rock"]
    axes = {"calm", "sound_electronic", "electronic", "rock"}
    waves = sorted(key for key, terms in qa167.TERMS.items() if terms <= axes)
    removed = "calm+genre:electronic"
    assert removed in waves
    return {
        "recording_id": str(uuid4()),
        "variant_id": str(uuid4()),
        "input_sha256": "a" * 64,
        "manifest_sha256": qa167.MODEL,
        "profiles": {
            "priority": {
                "scores": {name: 0.5 if name in tags else 0.0 for name in thresholds},
                "thresholds": thresholds,
                "tags": tags,
                "waves": waves,
            }
        },
        "confirmed": {
            "input_sha256": "a" * 64,
            "profile": "priority",
            "removed": [removed],
            "waves": [key for key in waves if key != removed],
        },
    }


def test_projection_honors_each_manual_field_and_does_not_restore_rejected_pair(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    result = qa167.verified_score(score(monkeypatch))
    doc = {"qa167_v1": result}
    public = qa167.projected_qa167(doc)
    assert public and "input_sha256" not in public
    assert "calm+genre:electronic" not in public["waves"]
    assert "g.electronic" in public["waves"]
    assert "sound_electronic" in public["tags"]
    assert qa167.projected_qa167({**doc, "audio_variant_id": str(uuid4())}) is None
    for field, proof, remaining in (
        ("moods", {"source": "USER"}, {"rock", "electronic"}),
        ("genres", {"locked": True}, {"calm", "sound_electronic"}),
    ):
        view = qa167.projected_qa167({**doc, "provenance": {field: proof}})
        assert view and set(view["tags"]) == remaining
        assert all(qa167.TERMS[name] <= remaining for name in view["waves"])
    assert "rock" in result["tags"] and "calm" in result["tags"]


@pytest.mark.parametrize("error", ["threshold", "unknown", "nan", "altered", "rejected", "model"])
def test_malformed_results_cannot_be_published(monkeypatch: pytest.MonkeyPatch, error: str) -> None:
    item = score(monkeypatch)
    priority = item["profiles"]["priority"]
    if error == "threshold":
        priority["thresholds"]["calm"] = 0.01
    elif error == "nan":
        priority["scores"]["calm"] = float("nan")
    elif error == "unknown":
        priority["tags"].append("new")
    elif error == "altered":
        item["confirmed"]["input_sha256"] = "b" * 64
    elif error == "rejected":
        item["confirmed"]["waves"].append("calm+genre:electronic")
    else:
        item["manifest_sha256"] = "f" * 64
    with pytest.raises(ValueError):
        qa167.verified_score(item)
