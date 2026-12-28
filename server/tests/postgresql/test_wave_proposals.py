"""QA-only experiment. A room member can suggest but only the host can enqueue."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass, field
from datetime import UTC, datetime
from hashlib import sha256
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import ArtistCreditRow, RecordingRow
from autplay.adapters.postgresql.wave import SqlAlchemyWaveService
from autplay.domain.auth import Principal
from autplay.domain.wave import MAX_QUEUE, Availability, WaveConflict, WaveForbidden, WaveRoom
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker

from .test_wave_runtime import _principal


@dataclass
class ProposalInbox:
    """One serialized QA inbox per room, deliberately outside the API and persisted queue."""

    service: SqlAlchemyWaveService
    room_id: UUID
    pending: deque[tuple[UUID, Principal, UUID]] = field(default_factory=deque)

    def offer(self, member: Principal, key: UUID, recording: UUID, now: datetime) -> None:
        room = self.service.snapshot(self.room_id, member, now)
        if room.self_role != "MEMBER":
            raise WaveForbidden()
        offer = (key, member, recording)
        if offer in self.pending:
            return
        if len(self.pending) >= MAX_QUEUE or any(row[0] == key for row in self.pending):
            raise WaveConflict()
        self.pending.append(offer)

    def accept(self, host: Principal, expected: WaveRoom, now: datetime) -> None:
        key, member, recording = self.pending[0]
        self.service.snapshot(self.room_id, member, now)
        self.service.command(
            self.room_id,
            host,
            "QUEUE_NEXT",
            f"proposal-{key}",
            sha256(key.bytes + recording.bytes).digest(),
            expected.version,
            expected.command_sequence,
            recording,
            now,
        )
        self.pending.popleft()


def test_room_proposals_and_host_next_share_fifo_and_capacity(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    now = datetime.now(UTC)
    try:
        with sessions.begin() as s:
            host, first, second, *others = [_principal(s, f"listener-{i}") for i in range(9)]
            credit = ArtistCreditRow(display_name="QA", normalized_name="qa")
            s.add(credit)
            s.flush()
            songs = [
                RecordingRow(artist_credit_id=credit.artist_credit_id, title=t, normalized_title=t)
                for t in ("current", "tail", "one", "two", "manual", "last", "overflow")
            ]
            s.add_all(songs)
            s.flush()
            current, tail, one, two, manual, last, overflow = [r.recording_id for r in songs]
        service = SqlAlchemyWaveService(sessions)
        room = service.create(host, now, allow_code_join=True)
        rid = room.room_id

        def snapshot() -> WaveRoom:
            return service.snapshot(rid, host, now)

        def insert(song: UUID, kind: str) -> None:
            state = snapshot()
            service.command(
                rid,
                host,
                kind,
                str(song),
                sha256(song.bytes).digest(),
                state.version,
                state.command_sequence,
                song,
                now,
            )

        insert(current, "QUEUE")
        insert(tail, "QUEUE")
        before = snapshot()
        entry = before.queue[0]
        service.timing(rid, host, before.command_sequence, 60, 25, 30, now)
        service.preflight(
            rid,
            host,
            entry.queue_entry_id,
            current,
            before.version,
            Availability.LOCAL,
            True,
            now,
        )
        assert service.start(
            rid, host, entry.queue_entry_id, current, before.version, before.command_sequence, now
        )["started"]

        for member in (first, second, *others[:-1]):
            service.join(room.code, member, now)
        assert len(snapshot().members) == 8
        with pytest.raises(WaveConflict):
            service.join(room.code, others[-1], now)
        inbox = ProposalInbox(service, rid)
        with pytest.raises(WaveForbidden):
            inbox.offer(others[-1], uuid4(), overflow, now)
        key = uuid4()
        inbox.offer(second, key, two, now)
        inbox.offer(first, uuid4(), one, now)
        inbox.offer(second, key, two, now)
        with pytest.raises(WaveConflict):
            inbox.offer(second, key, one, now)
        assert len(inbox.pending) == 2
        stale = snapshot()
        assert [e.recording_id for e in stale.queue] == [current, tail]
        with pytest.raises(WaveForbidden):
            inbox.accept(first, stale, now)
        insert(manual, "QUEUE_NEXT")
        with pytest.raises(WaveConflict):
            inbox.accept(host, stale, now)
        assert len(inbox.pending) == 2
        inbox.accept(host, snapshot(), now)
        inbox.accept(host, snapshot(), now)
        actual = service.snapshot(rid, second, now)
        assert [e.recording_id for e in actual.queue] == [current, manual, two, one, tail]
        assert actual.queue[0] == entry and not inbox.pending
        print("members=8 rejected=9 queue=current,manual,second,first,tail pending=0")

        # Seed the remaining programmed tail in one statement. Exercise 99 -> 100 -> 101
        # through public service commands, including a rejected proposal at capacity.
        with sessions.begin() as s:
            s.execute(
                text("""
                INSERT INTO wave.queue_entry (queue_entry_id,room_id,recording_id,position)
                SELECT uuidv7(), :rid, :recording, n FROM generate_series(5,98) AS n
            """),
                {"rid": rid, "recording": tail},
            )
        assert len(snapshot().queue) == 99
        inbox.offer(first, uuid4(), last, now)
        inbox.accept(host, snapshot(), now)
        full = snapshot()
        assert len(full.queue) == 100
        assert full.queue[4].recording_id == last
        assert [e.position for e in full.queue] == list(range(100))
        inbox.offer(second, uuid4(), overflow, now)
        with pytest.raises(WaveConflict):
            inbox.accept(host, full, now)
        with pytest.raises(WaveConflict):
            insert(overflow, "QUEUE_NEXT")
        final = snapshot()
        assert final.queue == full.queue and final.version == full.version
        assert final.command_sequence == full.command_sequence and len(inbox.pending) == 1
        print("positions=0..99 rejected=101 for both paths, queue and sequence unchanged")
    finally:
        engine.dispose()
