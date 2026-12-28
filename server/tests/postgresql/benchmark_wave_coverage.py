"""Opt-in paired Wave benchmark. Pass this file explicitly to the PostgreSQL test harness."""

import json
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from socket import socket, socketpair
from statistics import median
from time import perf_counter
from uuid import UUID, uuid4

from autplay.adapters.postgresql.models import ArtistRow, ReleaseGroupRow
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.application.recommendations import (
    RecommendationPipelineRunner,
    baseline_pipeline_definition,
)
from autplay.domain.recommendations import RecommendationQuery, RecommendationSurface
from autplay.entrypoints.recommendation_http import _item
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker
from starlette.responses import JSONResponse

from .test_recommendation_credits import _credit
from .test_recommendation_runtime import _principal, _seed_many_candidates

_TRIALS = 18


# Preserve both credit orders and the 60 oldest alternatives of the 1.1.7 fixture.
def _seed(s: Session) -> tuple[UUID, set[UUID]]:
    owner = _principal(s, "duo-test")
    _seed_many_candidates(s, owner, 15001)
    s.execute(
        text("""INSERT INTO catalog.artist_credit(artist_credit_id,display_name,normalized_name)
             SELECT uuidv7(),'alternative-'||n,'alternative-'||n
             FROM p11_candidates WHERE n <= 60""")
    )
    alt = set(
        s.scalars(
            text("""UPDATE catalog.recording rec SET artist_credit_id = a.artist_credit_id
             FROM p11_candidates p JOIN catalog.artist_credit a
              ON a.normalized_name='alternative-'||p.n
             WHERE p.recording_id=rec.recording_id AND p.n<=60 RETURNING rec.recording_id""")
        )
    )
    assert len(alt) == 60
    s.execute(
        text("CREATE TEMP TABLE duo_map (idx integer primary key, credit uuid) ON COMMIT DROP")
    )
    values = []
    for i in range(50):
        a, b = uuid4(), uuid4()
        for artist, part in ((a, "left"), (b, "right")):
            label = f"{part}-{i}"
            s.add(
                ArtistRow(
                    artist_id=artist,
                    name=label,
                    normalized_name=label,
                    sort_name=label,
                    identity_status="ACTIVE",
                )
            )
        s.flush()
        for j, (first, second) in enumerate(((a, b), (b, a))):
            credit = _credit(s, (first, "PRIMARY"), (second, "PRIMARY"))
            title = f"pair-{i}-{j}"
            s.add(
                ReleaseGroupRow(
                    artist_credit_id=credit, title=title, normalized_title=title, primary_type="EP"
                )
            )
            values.append(dict(idx=i + 50 * j, credit=credit))
    s.flush()
    s.execute(text("INSERT INTO duo_map VALUES (:idx,:credit)"), values)
    s.execute(
        text("""UPDATE catalog.recording r SET artist_credit_id=a.credit
        FROM p11_candidates p JOIN duo_map a ON p.n%100=a.idx
        WHERE p.n>60 AND p.recording_id=r.recording_id""")
    )
    return owner.user_id, alt


def _expand(s: Session) -> None:
    for stmt in (
        """CREATE TEMP TABLE team ON COMMIT DROP AS
                   SELECT i,uuidv7() a,uuidv7() b FROM generate_series(0,1999) AS g(i)""",
        """INSERT INTO catalog.artist(artist_id,name,sort_name,normalized_name)
                   SELECT id,id::text,id::text,id::text FROM team
                   CROSS JOIN LATERAL unnest(ARRAY[a,b]) AS x(id)""",
        """CREATE TEMP TABLE labels ON COMMIT DROP AS
                   SELECT 2*i+j k,uuidv7() c,CASE WHEN j=0 THEN a ELSE b END p,
                          CASE WHEN j=0 THEN b ELSE a END q
                   FROM team CROSS JOIN generate_series(0,1) AS dir(j)""",
        """INSERT INTO catalog.artist_credit(artist_credit_id,display_name,normalized_name)
                   SELECT c, 'joint-'||k,'joint-'||k FROM labels""",
        """INSERT INTO catalog.artist_credit_name(
                   artist_credit_id,position,artist_id,credited_name,join_phrase,role)
                   SELECT c,0,p,p::text,' & ','PRIMARY' FROM labels
                   UNION ALL SELECT c,1,q,q::text,'','PRIMARY' FROM labels""",
        """INSERT INTO catalog.release_group(artist_credit_id,title,normalized_title,primary_type)
                   SELECT c,'release-'||k,'release-'||k,'EP' FROM labels""",
        """UPDATE catalog.recording r SET artist_credit_id=l.c FROM labels l
                   WHERE r.normalized_title LIKE 'track-%'
                     AND CAST(substr(r.normalized_title,7) AS int)>60
                     AND CAST(substr(r.normalized_title,7) AS int)%4000=l.k""",
    ):
        s.execute(text(stmt))


def _verify_dataset(s: Session, duos: int) -> None:
    # After _expand(), old credits remain in the catalog. Only count credits in recordings.
    row = (
        s.execute(
            text("""
        WITH per_track AS (
            SELECT r.recording_id, r.artist_credit_id,
                   count(n.artist_id) AS members,
                   count(DISTINCT n.artist_id) FILTER (WHERE n.role='PRIMARY') AS primary_count,
                   array_agg(n.artist_id ORDER BY n.artist_id) AS pair
            FROM catalog.recording r
            LEFT JOIN catalog.artist_credit_name n USING (artist_credit_id)
            GROUP BY r.recording_id, r.artist_credit_id
        )
        SELECT count(*) AS recordings,
               count(*) FILTER (WHERE members=0) AS alternatives,
               count(*) FILTER (WHERE members=2 AND primary_count=2) AS duo_recordings,
               count(DISTINCT pair) FILTER (WHERE members=2) AS duos,
               count(DISTINCT artist_credit_id) FILTER (WHERE members=2) AS ordered_credits,
               (SELECT count(DISTINCT n.artist_id) FROM catalog.recording
                JOIN catalog.artist_credit_name n USING (artist_credit_id)
                WHERE n.role='PRIMARY') AS primary_artists
        FROM per_track
    """)
        )
        .mappings()
        .one()
    )
    assert dict(row) == dict(
        recordings=15001,
        alternatives=60,
        duo_recordings=14941,
        duos=duos,
        ordered_credits=2 * duos,
        primary_artists=2 * duos,
    )


def _transfer(sender: socket, receiver: socket, body: bytes) -> None:
    # Loopback only. Keep the payload smaller than the socket buffer per write.
    for offset in range(0, len(body), 8192):
        chunk = body[offset : offset + 8192]
        sender.sendall(chunk)
        received = bytearray()
        while len(received) < len(chunk):
            part = receiver.recv(len(chunk) - len(received))
            assert part
            received.extend(part)
        assert received == chunk


def test_paired_wave_coverage(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    sender, receiver = socketpair()
    sender.settimeout(3)
    receiver.settimeout(3)
    try:
        with sessions.begin() as session:
            owner, alternatives = _seed(session)
        query = RecommendationQuery(owner, RecommendationSurface.RECOMMENDATIONS, limit=50, seed=19)
        pipeline = baseline_pipeline_definition("5")
        runner = RecommendationPipelineRunner()
        until = datetime.now(UTC) + timedelta(days=1)
        runtimes = {
            policy: SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version=policy)
            for policy in ("5", "6")
        }
        for duos in (50, 2000):
            with sessions.begin() as session:
                if duos == 2000:
                    _expand(session)
                _verify_dataset(session, duos)
                session.execute(text("ANALYZE"))
            fingerprints: dict[str, tuple[str, str]] = {}
            samples: dict[str, list[list[float]]] = {"5": [], "6": []}
            for trial in range(-1, _TRIALS):
                for policy in ("5", "6") if trial % 2 == 0 else ("6", "5"):
                    start = perf_counter()
                    snap = runtimes[policy].capture(
                        owner, retained_until=until, include_short_term_interest=True
                    )
                    captured = perf_counter()
                    ranked = runner.run(query, snap, pipeline)
                    ranked_at = perf_counter()
                    body = bytes(JSONResponse([_item(UUID(int=0), item) for item in ranked]).body)
                    encoded = perf_counter()
                    _transfer(sender, receiver, body)
                    sent = perf_counter()
                    ids = {track.recording_id for track in snap.tracks}
                    results = {item.recording_id for item in ranked}
                    assert len(ids) == len(snap.tracks) == 1024
                    assert len(results) == len(ranked) == query.limit
                    assert results <= ids
                    fingerprint = (snap.reference.input_snapshot_sha256, sha256(body).hexdigest())
                    assert fingerprints.setdefault(policy, fingerprint) == fingerprint
                    if trial < 0:
                        print(
                            "coverage",
                            json.dumps(
                                {
                                    "duos": duos,
                                    "policy": policy,
                                    "pipeline": pipeline.version,
                                    "manifest": pipeline.manifest_sha256,
                                    "seed": query.seed,
                                    "old_in_snapshot": len(ids & alternatives),
                                    "old_ranked": len(results & alternatives),
                                    "bytes": len(body),
                                    "input_and_ranking": fingerprint,
                                }
                            ),
                            flush=True,
                        )
                        continue
                    samples[policy].append(
                        [
                            round(1000 * (captured - start), 3),
                            round(1000 * (ranked_at - captured), 3),
                            round(1000 * (encoded - ranked_at), 3),
                            round(1000 * (sent - encoded), 3),
                        ]
                    )
            for policy, trials in samples.items():
                print(
                    "timing",
                    json.dumps(
                        {
                            "duos": duos,
                            "policy": policy,
                            "trials": len(trials),
                            "stages": ["capture", "rank", "encode_items", "socket_pair"],
                            "median_ms": [
                                round(median(values), 3) for values in zip(*trials, strict=True)
                            ],
                            "samples_ms": trials,
                        }
                    ),
                    flush=True,
                )
    finally:
        sender.close()
        receiver.close()
        engine.dispose()
