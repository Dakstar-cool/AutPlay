"""Build a private calibration cache from trusted QA167 runs and one read-only Vault snapshot."""

import argparse
import hashlib
import json
import os
from pathlib import Path
from typing import TYPE_CHECKING, Any
from uuid import UUID

import numpy as np
from autplay.adapters.postgresql.qa167_vectors import ALL_AUDIO_SQL, VISIBLE_AUDIO_SQL
from pgvector import Vector
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session

if TYPE_CHECKING or __package__:
    from . import qa167_vector as vector
else:
    import qa167_vector as vector

_CATALOG = (
    """
SELECT a.recording_id, a.audio_variant_id, encode(a.input_sha256,'hex'),
       CASE WHEN lower(trim(ac.normalized_name)) IN
                    ('', 'unknown', 'unknown artist', '<unknown>', 'various artists')
                THEN 'uncredited/' || md5(CAST(a.recording_id AS text))
                ELSE md5(ac.normalized_name) END, md5(a.normalized_title)
FROM ("""
    + ALL_AUDIO_SQL
    + """) a
JOIN catalog.recording r ON r.recording_id=a.recording_id
JOIN catalog.artist_credit ac USING (artist_credit_id)
ORDER BY a.input_sha256, a.recording_id
"""
)

_OLD = (
    """
SELECT e.recording_id, e.audio_variant_id, vector_send(e.embedding)
FROM ml.recording_embedding e JOIN ml.embedding_model m USING(embedding_model_id)
JOIN ("""
    + ALL_AUDIO_SQL
    + """) a USING (recording_id, audio_variant_id)
WHERE e.retired_at IS NULL AND m.model_key='clap-music-speech'
  AND m.version='195c3a3-waveform-v1' AND m.dimension=512
"""
)


def snapshot(owner: UUID, url: str) -> tuple[list[list[str]], dict[str, Any]]:
    engine = create_engine(url, hide_parameters=True, connect_args={"connect_timeout": 5})
    try:
        with Session(engine) as session, session.begin():
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
            session.execute(text("SET LOCAL lock_timeout='650ms'"))
            session.execute(text("SET LOCAL statement_timeout='30s'"))
            params = {"owner": owner}
            visible = set(session.scalars(text(VISIBLE_AUDIO_SQL), params))
            rows = [
                [str(rid), str(vid), h, vector.MODEL, artist, title, "f" if rid in visible else "t"]
                for rid, vid, h, artist, title in session.execute(text(_CATALOG), params)
            ]
            old = {}
            for rid, _, blob in session.execute(text(_OLD), params):
                if str(rid) in old:
                    raise ValueError("Ambiguous CLAP reference")
                old[str(rid)] = Vector.from_binary(bytes(blob)).to_numpy()
            return rows, old
    finally:
        engine.dispose()


def build(
    rows: list[list[str]], old: dict[str, Any], roots: list[Path], output: Path
) -> dict[str, Any]:
    """Publish a manifest last so an interrupted run cannot be imported."""
    selected = []
    for row in rows:
        digest = row[2]
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError("Invalid input digest")
        for root in roots:
            path = root / "scores" / digest[:2] / (digest + ".json")
            if path.is_file():
                selected.append((row, path))
                break
    if (
        not selected
        or len({row[0] for row, _ in selected}) != len(selected)
        or len({row[2] for row, _ in selected}) != len(selected)
    ):
        raise ValueError("Empty cache or duplicate recording or file")
    output.mkdir(mode=0o700, parents=True, exist_ok=False)
    pooled = np.lib.format.open_memmap(
        output / "pooled.npy",
        mode="w+",
        dtype=np.float32,
        shape=(len(selected), sum(vector.SIZES.values())),
    )
    baseline = np.zeros((len(selected), 512), np.float32)
    segmented = 0
    for i, (row, path) in enumerate(selected):
        item = json.loads(path.read_bytes())
        identity = [
            item[key] for key in ("recording_id", "variant_id", "input_sha256", "manifest_sha256")
        ]
        if identity != row[:4] or row[3] != vector.MODEL:
            raise ValueError("Stale QA167 cache or wrong model")
        parts = vector.source_parts(path.with_suffix(".npz"), item)
        pooled[i] = vector.merge_parts(parts)
        segmented += int(len(parts) > 1)
        if row[0] in old:
            value = old[row[0]]
            if value.shape != (512,) or not np.isfinite(value).all() or not np.linalg.norm(value):
                raise ValueError("Invalid CLAP baseline")
            baseline[i] = value
    pooled.flush()
    np.save(output / "old.npy", baseline, allow_pickle=False)
    (output / "rows.json").write_text(json.dumps([row for row, _ in selected]), encoding="utf-8")
    info: dict[str, Any] = dict(
        count=len(selected),
        missing=len(rows) - len(selected),
        segmented=segmented,
        baseline=int(np.count_nonzero(baseline.any(axis=1))),
    )
    for name in ("rows.json", "pooled.npy", "old.npy"):
        with (output / name).open("rb") as stream:
            info[Path(name).stem + "_sha256"] = hashlib.file_digest(stream, "sha256").hexdigest()
    (output / "manifest.json").write_text(json.dumps(info), encoding="utf-8")
    return info


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--owner", type=UUID, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("results", type=Path, nargs="+")
    args = parser.parse_args()
    url, file = os.getenv("AUTPLAY_DATABASE_URL"), os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if bool(url) == bool(file):
        parser.error("Configure precisely one database URL source")
    try:
        rows, old = snapshot(args.owner, url or Path(str(file)).read_text().strip())
        print(json.dumps(build(rows, old, args.results, args.output)))
    except Exception as error:
        parser.exit(1, f"QA167 cache failed ({type(error).__name__})\n")


if __name__ == "__main__":
    main()
