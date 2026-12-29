"""Exercise local transfer selection and publication without network or real music."""

import json
import sys
from collections import Counter
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "tools"))
try:
    import recover_vault as recovery
finally:
    sys.path.pop(0)


def evidence(**values):
    return replace(
        recovery.Evidence(
            uuid4(), "artist", "song", None, "STUDIO", 180000, b"a" * 32, 800, b"full"
        ),
        **values,
    )


def test_dedup_needs_complete_unambiguous_edition(monkeypatch):
    file = evidence()
    index = recovery.AudioIndex()
    assert index.decide(file) == ("new_audio", None)
    index.add(file)
    assert index.decide(evidence()) == ("same_bytes", file.recording_id)
    assert index.decide(evidence(byte_size=123)) == ("conflicting_bytes", None)
    assert index.decide(evidence(title="live")) == ("conflicting_bytes", None)
    alternate = evidence(sha256=b"b" * 32)
    assert index.decide(alternate) == ("different_edition", None)
    monkeypatch.setattr(recovery, "compare", lambda a, b, *, duration_ms: True)
    assert index.decide(alternate) == ("same_audio", file.recording_id)
    assert index.decide(replace(alternate, title="edit")) == ("ambiguous_audio", None)
    index.add(evidence(sha256=b"c" * 32))
    assert index.decide(alternate) == ("ambiguous_audio", None)


def test_two_refs_share_a_candidate_and_missing_source_never_fetches(tmp_path):
    owner = uuid4()
    plan = [
        {"artist": "Artist", "title": "Song", "duration_ms": 180000, "candidate_id": "provider:id"}
    ]

    def row(plan):
        return SimpleNamespace(
            state="CANCELLED",
            target=None,
            edition=None,
            ref=uuid4(),
            plan=plan,
            raw_duration_ms=180000,
            raw_album=None,
            raw_artist="Artist",
            raw_title="Song",
            job_id=uuid4(),
            import_entry_id=uuid4(),
        )

    session = Mock()
    session.execute.return_value = [row(plan), row(plan), row(None)]
    counts = Counter()
    groups = recovery.requests(session, owner, True, counts)
    assert len(groups) == 1
    key, members = next(iter(groups.items()))
    assert len(members) == 2
    assert counts["cancelled_pending"] == 3 and counts["cancelled_without_plan"] == 1
    assert recovery.inspect_group(tmp_path / key, members, counts) is None
    assert counts["no_local_receipt"] == 2
    session.execute.return_value = []
    recovery.requests(session, owner, True, counts, members)
    assert set(session.execute.call_args.args[1]["entries"]) == {m.entry for m in members}


@pytest.mark.parametrize("reason", ["duration", "album", "requested_edit", "native", "policy"])
def test_do_not_silently_change_version(reason):
    ref = recovery.Request(uuid4(), "Artist", "Song", 180000, None, False, uuid4(), uuid4())
    item = {"artist": "Artist", "title": "Song", "duration_ms": 180000}
    receipt = SimpleNamespace(
        policy_reasons=(), payload=json.dumps([item]), source_metadata={"fields": dict(item)}
    )
    assert recovery.matches(receipt, ref)
    if reason == "duration":
        ref = replace(ref, duration=178000 - 1)
    elif reason == "album":
        receipt.source_metadata["fields"]["album"] = "Live at the Theatre"
    elif reason == "native":
        receipt.source_metadata["fields"]["title"] = "Song - remix"
    elif reason == "requested_edit":
        ref = replace(ref, album="Remix")
    else:
        receipt.policy_reasons = ("rejected",)
    assert not recovery.matches(receipt, ref)


def test_local_resume_checkpoints_only_after_confirmed_transitions(tmp_path):
    backend = Mock()
    target = uuid4()
    opened = {"state": "UPLOADING", "upload_id": str(uuid4()), "recording_id": str(target)}
    renewed = {**opened, "upload_id": str(uuid4())}
    complete = {**renewed, "state": "PUBLISHED"}
    backend.resume_receipt.side_effect = [renewed, complete]
    checkpoint = tmp_path / "publication.json"
    assert recovery.publish(backend, Mock(), opened, checkpoint) == target
    assert json.loads(checkpoint.read_bytes()) == complete
    assert backend.resume_receipt.call_args.args[1] == renewed
    assert backend.mock_calls[0][0] == "resume_receipt"
    assert len(backend.mock_calls) == 2


def test_wrong_staging_writer_refuses_before_creating_private_file(monkeypatch):
    root = Mock()
    root.__truediv__ = Mock(return_value=Mock())
    stage = root / "staging"
    stage.is_symlink.return_value = False
    stage.stat.return_value.st_uid = 999
    monkeypatch.setattr(recovery, "os", SimpleNamespace(name="posix", geteuid=lambda: 0))
    with pytest.raises(PermissionError):
        recovery.check_writer(root)
    monkeypatch.setattr(recovery.os, "geteuid", lambda: 999)
    recovery.check_writer(root)
    stage.is_symlink.return_value = True
    with pytest.raises(PermissionError):
        recovery.check_writer(root)


def test_mismatched_native_source_never_reaches_audio_or_upload(monkeypatch, tmp_path):
    work = tmp_path / recovery.key_for("original")
    work.mkdir()
    (work / "receipt.json").write_text("{}")
    (work / "publication.json").write_text('{"state":"UPLOADING"}')
    receipt = SimpleNamespace(source_metadata={"provider": "YOUTUBE", "source_id": "different"})
    monkeypatch.setattr(recovery.bridge, "read_receipt", lambda path, root: receipt)
    stats = Counter()
    assert recovery.inspect_group(work, [Mock()], stats) is None
    assert stats == {"review_source": 1}


def test_retry_link_rechecks_intent_after_contention(monkeypatch):
    from contextlib import nullcontext

    from autplay.application import sync, vault_recovery

    conflict = recovery.OperationalError(None, None, SimpleNamespace(sqlstate="55P03"))
    sessions = Mock()
    sessions.begin.side_effect = [conflict, nullcontext(Mock())]
    monkeypatch.setattr(recovery.time, "sleep", Mock())
    monkeypatch.setattr(sync, "_acquire_sync_owner_publish_lock", Mock())
    mark = Mock()
    monkeypatch.setattr(vault_recovery, "mark_ready", mark)
    monkeypatch.setattr(recovery, "requests", Mock(return_value={}))
    result = recovery.link_receipt(sessions, uuid4(), True, "key", [Mock()], uuid4(), b"a" * 32)
    assert result["withdrawn"] == 1
    assert sessions.begin.call_count == 2
    mark.assert_not_called()


@pytest.mark.parametrize("conflict", [True, False])
def test_check_drafts_requires_live_audio_and_does_not_transfer(tmp_path, monkeypatch, conflict):
    from contextlib import nullcontext
    from dataclasses import astuple

    from autplay.application import vault_recovery

    owner, draft = uuid4(), uuid4()
    history = evidence()
    request = recovery.Request(
        uuid4(), "artist", "song", 180000, None, False, uuid4(), uuid4(), history.recording_id
    )
    key = recovery.key_for("candidate")
    work = tmp_path / key
    work.mkdir()
    data = {"state": "UPLOADING", "ref_id": str(draft)}
    (work / "publication.json").write_text(json.dumps(data))
    sessions = Mock()
    session = Mock()
    sessions.begin.side_effect = lambda: nullcontext(session)
    session.scalars.return_value = [draft]
    session.execute.return_value.one_or_none.return_value = astuple(history)
    monkeypatch.setattr(recovery, "requests", Mock(return_value={key: [request]}))
    incoming = evidence(title="remix" if conflict else "song")
    receipt = SimpleNamespace(identity="a" * 64, payload=b"verified")
    monkeypatch.setattr(
        recovery, "inspect_group", Mock(return_value=(receipt, data, [request], incoming))
    )
    retire = Mock(return_value=True)
    monkeypatch.setattr(vault_recovery, "retire_bridge_draft", retire)
    results = recovery.check_drafts(sessions, owner, tmp_path, True, False, 1)
    if conflict:
        assert results == {"changed": 1}
        retire.assert_not_called()
    else:
        assert results == {"eligible": 1}
        assert retire.call_args.kwargs["origin"] == request.ref
        assert retire.call_args.kwargs["draft"] == draft
        assert retire.call_args.kwargs["apply"] is False
