import json
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.media.recording_audit import Edition
from autplay.adapters.postgresql.recording_reference import _validated, evidence
from autplay.domain.recording_evidence import (
    Document,
    assess,
    check_version,
    reference_bitrate,
    screen,
)
from autplay.domain.vault import MediaValidationError
from autplay.entrypoints import acoustic_queue
from autplay.entrypoints.acoustic_queue import Worker, run
from sqlalchemy.exc import SQLAlchemyError


def sample() -> tuple[Document, set[str], dict[str, Document]]:
    mbid, work, group = [str(uuid4()) for _ in range(3)]
    code = "USAA12312345"
    row = dict(id=mbid, artists=["Artist"], title="Song", duration=180, isrcs=[code])
    job = dict(
        artist="Artist",
        title="Song",
        seconds=180,
        tags={},
        matches=[dict(id=group, score=0.99, recordings=[row])],
    )
    doc = {
        "id": mbid,
        "title": "Song",
        "artist-credit": [{"artist": {"name": "Artist"}}],
        "isrcs": [code],
        "releases": [{"id": str(uuid4()), "status": "Official"}],
        "relations": [
            {
                "type": "performance",
                "direction": "forward",
                "target-type": "work",
                "work": {"id": work},
                "attributes": [],
            }
        ],
    }
    reverse = {
        "id": work,
        "relations": [
            {
                "type": "performance",
                "direction": "backward",
                "recording": {"id": mbid},
                "attributes": [],
            }
        ],
    }
    return job, {code}, {"recording": doc, "work": reverse}


def test_inconclusive_and_mixed_credits_do_not_veto() -> None:
    job, _, _ = sample()
    hit = job["matches"][0]
    row = hit["recordings"][0]
    row["artists"] = ["Other"]
    assert screen(job) == "artist_conflict"
    hit["score"] = 0.95
    assert screen(job) == "review"
    hit["score"] = 1
    row["artists"].append("Artist")
    assert screen(job) == "matched"
    job["matches"] = []
    assert screen(job) == "review"
    job["tags"] = {"album": "Минусовки бесплатно"}
    assert screen(job) == "backing_track"


@pytest.mark.parametrize(
    "reason", ["cover", "reverse", "version", "duration", "ambiguous", "missing", "rival"]
)
def test_do_not_promote_ambiguous_evidence(reason: str) -> None:
    job, codes, docs = sample()
    if reason == "cover":
        docs["recording"]["relations"][0]["attributes"] = ["cover"]
    if reason == "reverse":
        docs["work"]["relations"] = []
    if reason == "version":
        docs["recording"]["disambiguation"] = "live"
    if reason == "duration":
        job["seconds"] += 3
    if reason == "missing":
        codes.clear()
    rows = job["matches"][0]["recordings"]
    if reason in ("ambiguous", "rival"):
        rows.append(
            dict(rows[0], id=str(uuid4()), artists=["Other" if reason == "rival" else "Artist"])
        )
    result = assess(job, codes, lambda k, _: docs[k])
    assert not result["unique"]
    if reason == "cover":
        assert result["status"] == "cover"


def test_binding(tmp_path: Path) -> None:
    job, codes, docs = sample()
    sha = "a" * 64
    result = assess(job, codes, lambda k, _: docs[k])
    assert result["unique"]
    record = (
        job
        | result
        | dict(
            sha256=sha,
            reference=True,
            signal={"reasons": []},
            decision="matched",
            bitrate_bps=192000,
            version_check="checked",
            fingerprint="f" * 100,
        )
    )
    root = tmp_path / "reviews"
    root.mkdir()
    path = root / (sha + ".json")
    path.write_text(json.dumps(record))
    bound = evidence(tmp_path, sha, "Artist", "Song")
    assert bound is not None
    assert bound["isrc"] in codes
    assert not evidence(tmp_path, sha, "Different", "Song")
    for changed in (
        {"sha256": "b" * 64},
        {"version_check": "ambiguous"},
        {"version_check": "live"},
        {"bitrate_bps": 191999},
        {"bitrate_bps": None},
        {"signal": {"reasons": ["steady_noise"]}},
        {"status": "cover"},
    ):
        path.write_text(json.dumps(record | changed))
        assert not evidence(tmp_path, sha, "Artist", "Song")


def test_decision_unlinked_before_request_is_not_resubmitted(tmp_path: Path) -> None:
    exchange = tmp_path / "exchange"
    folder = exchange / "candidate-abcdefgh"
    folder.mkdir(parents=True)
    (folder / "request.json").write_text("{}")
    worker = Mock()
    worker.state = tmp_path
    stop = Mock()
    stop.wait.side_effect = [False, False, True]
    run(exchange, worker, stop)
    worker.process.assert_called_once()
    assert (folder / "claimed.json").exists()


def stored() -> Document:
    return dict(
        artist="Artist",
        title="Song",
        sha256="a" * 64,
        score=0.99,
        duration_ms=180000,
        isrc="USAA12312345",
        **{k: str(uuid4()) for k in ("mbid", "acoustid", "work", "release")},
    )


def test_vault_reuse_requires_exact_evidence() -> None:
    def valid(proof: Document, payload: bytes | None = b"AQ" + b"x" * 100) -> Document | None:
        return _validated(
            payload, {"recording_reference": proof}, "a" * 64, "Artist", "Song", 180000
        )

    proof = stored()
    validated = valid(proof)
    assert validated is not None
    assert validated["isrc"] == proof["isrc"]
    for fields in (
        {"score": 0.96},
        {"title": "Song (Live)"},
        {"artist": "Another artist"},
        {"duration_ms": 182001},
        {"mbid": "bad"},
        {"sha256": "b" * 64},
        {"isrc": "bad"},
    ):
        assert not valid(proof | fields)
    for payload in (None, b"", b"malformed", b"z" * 100):
        assert not valid(proof, payload)


@pytest.mark.parametrize(
    "case", ["reused", "missing", "disabled", "offline", "catalog", "tags", "cover"]
)
def test_lookup_before_decoding(monkeypatch: pytest.MonkeyPatch, tmp_path: Path, case: str) -> None:
    song = tmp_path / "file"
    song.write_bytes(b"test")
    proof = stored()
    job: Document = dict(artist="Artist", title="Song", sha256=proof["sha256"], seconds=180)
    worker = Worker.__new__(Worker)
    worker.vault = None if case == "disabled" else Mock()
    worker.editions = (
        []
        if case == "catalog"
        else [Edition("Artist", "Song", "Album", 180, proof["isrc"], "catalog")]
    )
    worker.keys = (Mock(), Mock())
    api = Mock()
    worker.api = api
    worker.next_lookup = 0
    expected = proof | {"fingerprint": "AQstored"}
    lookup = Mock(return_value=None if case == "missing" else expected)
    if case == "offline":
        lookup.side_effect = SQLAlchemyError()
    monkeypatch.setattr(acoustic_queue, "lookup_reference", lookup)
    monkeypatch.setattr(acoustic_queue, "Session", nullcontext)
    tags = {"tags": {"isrc": "GBUM71805233"}, "cover": {"title": "Song (cover)"}}.get(case, {})
    monkeypatch.setattr(acoustic_queue, "recording_metadata", lambda _: (tags, 192000))
    fingerprint = Mock(return_value="AQfresh")
    monkeypatch.setattr(acoustic_queue, "acoustid_fingerprint", fingerprint)
    worker.identify(job, song)
    if case == "reused":
        assert job["fingerprint"] == "AQstored"
        assert job["vault_proof"]["mbid"] == proof["mbid"]
        fingerprint.assert_not_called()
        api.acoustid_matches.assert_not_called()
    else:
        assert "vault_proof" not in job
        fingerprint.assert_called_once_with(song)
        api.acoustid_matches.assert_called_once()
        assert job.get("vault_unavailable", False) == (case == "offline")


def test_corrupt_exchange_never_reaches_vault(tmp_path: Path) -> None:
    worker = Worker.__new__(Worker)
    worker.state = tmp_path
    (tmp_path / "pending").mkdir()
    folder = tmp_path / "candidate-abcdefgh"
    folder.mkdir()
    (folder / "audio").write_bytes(b"changed")
    job = dict(artist="Artist", title="Song", sha256="0" * 64, seconds=180, provider="hitmo")
    (folder / "claimed.json").write_text(json.dumps(job))
    with pytest.raises(ValueError):
        worker.process(folder, Mock())
    assert not list((tmp_path / "pending").iterdir())


@pytest.mark.parametrize(
    ("counts", "decision"),
    [((6, 3), "wrong_version"), ((2, 4), "wrong_version"), ((8, 1), "review"), ((2, 3), "review")],
)
def test_unidentified_audio_needs_both_edges(
    monkeypatch: pytest.MonkeyPatch, counts: tuple[int, int], decision: str
) -> None:
    worker = Worker.__new__(Worker)
    worker.editions = []
    job, _, _ = sample()
    job["matches"] = [dict(score=0.85, recordings=[])]
    monkeypatch.setattr(acoustic_queue, "inspect_audience", lambda _: counts)
    assert worker._screen(job, Path("audio")) == decision
    assert job["audience_windows"] == list(counts)
    assert (job["version_check"] == "suspected_live") == (decision == "wrong_version")


@pytest.mark.parametrize("case", ["title", "version", "requested", "matched", "album", "offline"])
def test_live_labels_and_protected_versions(monkeypatch: pytest.MonkeyPatch, case: str) -> None:
    job, _, docs = sample()
    worker = Worker.__new__(Worker)
    worker.editions = []
    monkeypatch.setattr(worker, "lookup", lambda kind, _: docs[kind])
    if case != "matched":
        job["matches"] = []
    if case == "requested":
        job["title"] = "Song (Live)"
        job["tags"] = {"version": "Live"}
    elif case != "offline":
        job["tags"] = {case: "Live" if case == "version" else "Song (Live)"}
    check = Mock(side_effect=MediaValidationError())
    monkeypatch.setattr(acoustic_queue, "inspect_audience", check)
    decision = worker._screen(job, Path("audio"))
    if case in ("title", "version"):
        assert decision == "wrong_version" and job["version_check"] == "live_tag"
    else:
        assert decision == ("matched" if case == "matched" else "review")
    assert check.call_count == int(case in ("offline", "album"))


@pytest.mark.parametrize("reason", ["performance", "note", "title", "vault"])
def test_live_rejected_before_publication(monkeypatch: pytest.MonkeyPatch, reason: str) -> None:
    job, _, docs = sample()
    doc = docs["recording"]
    if reason == "note":
        doc["disambiguation"] = "live, 2010-07-24: Milton Keynes"
    elif reason == "title":
        doc["title"] = "Song (Live at the Arena)"
        job["matches"][0]["recordings"][0]["title"] = doc["title"]
    else:
        doc["relations"][0]["attributes"] = ["live"]
    if reason == "vault":
        job.update(matches=[], vault_proof={"mbid": doc["id"]})
    worker = Worker.__new__(Worker)
    worker.editions = []
    lookup = Mock(return_value=doc)
    monkeypatch.setattr(worker, "lookup", lookup)
    assert worker._screen(job) == "wrong_version"
    assert job["version_check"] == "live"
    lookup.assert_called_once_with("recording", doc["id"])


def test_concert_ambiguity_and_explicit_requests() -> None:
    job, codes, docs = sample()
    doc = docs["recording"]
    doc["relations"][0]["attributes"] = ["live"]
    # A better group includes a plausible studio cut outside the narrow duration window.
    alternative = dict(job["matches"][0]["recordings"][0], id=str(uuid4()), duration=173)
    job["matches"].append(dict(id=str(uuid4()), score=1, recordings=[alternative]))
    lookup = Mock(return_value=doc)
    assert check_version(job, codes, lookup) == "ambiguous"
    job["title"] = "Song (Live)"
    assert check_version(job, codes, lookup) == "requested_live"
    job["title"] = "Live Forever"
    assert check_version(job, codes, lookup) == "unconfirmed"
    assert lookup.call_count == 1


def test_version_failures_do_not_become_a_positive_match() -> None:
    job, codes, docs = sample()
    doc = docs["recording"]
    doc["releases"][0]["title"] = "Live at the Arena"
    assert check_version(job, codes, Mock(return_value=doc)) == "checked"
    assert check_version(job, codes, Mock(return_value={})) == "unavailable"
    doc["artist-credit"][0]["artist"]["name"] = "Other"
    doc["disambiguation"] = "live"
    assert check_version(job, codes, Mock(return_value=doc)) == "ambiguous"
    job["matches"][0]["score"] = 0.95
    assert check_version(job, codes, Mock(return_value=doc)) == "unconfirmed"


@pytest.mark.parametrize(
    "bps,expected",
    [(None, False), (True, False), (96000, False), (191999, False), (192000, True), (320000, True)],
)
def test_reference_bitrate_threshold(bps: int | None, expected: bool) -> None:
    assert reference_bitrate(bps) is expected


def test_duration_requires_one_official_recording_close_to_both_timings() -> None:
    from autplay.domain.recording_evidence import duration_evidence

    job, _, docs = sample()
    doc = docs["recording"]
    doc["length"] = 180000
    job.update(seconds=178.15, provider="hitmo", sha256="d" * 64)
    lookup = Mock(return_value=doc)
    expected = 181.4
    result = duration_evidence(job, expected, lookup)
    assert result == dict(
        length_ms=180000,
        mbid=doc["id"],
        isrc=doc["isrcs"][0],
        expected=expected,
        sha256=job["sha256"],
        score=0.99,
    )
    invalid_recordings: tuple[Document, ...] = (
        {"length": 180500},
        {"length": 179000},
        {"length": None},
        {"releases": [{"id": "test", "status": "Bootleg"}]},
        {"isrcs": []},
        {"title": "Song (Remix)"},
        {"disambiguation": "live"},
        {"artist-credit": [{"artist": {"name": "Bliss"}}]},
        {"relations": [dict(doc["relations"][0], attributes=["cover"])]},
    )
    for bad in invalid_recordings:
        assert duration_evidence(job, expected, Mock(return_value=doc | bad)) is None
    assert duration_evidence(job, 182.3, lookup) is None
    assert duration_evidence(job, 179, lookup) is None
    invalid_jobs: tuple[Document, ...] = (
        {"provider": "soundcloud"},
        {"tags": {"isrc": "GBXXX9912345"}},
        {"version_check": "requested_live"},
        {"matches": []},
    )
    for diff in invalid_jobs:
        assert duration_evidence(job | diff, expected, lookup) is None
    group = job["matches"][0]
    group["score"] = 0.9899
    assert duration_evidence(job, expected, lookup) is None
    group["score"] = 1.0
    group["recordings"].append(dict(group["recordings"][0], id=str(uuid4())))
    assert duration_evidence(job, expected, lookup) is None
