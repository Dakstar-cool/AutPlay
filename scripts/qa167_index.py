"""Install, preview, publish or query QA167 vectors as a trusted server operator.

Run python -m scripts.qa167_index in the server environment. Use a trusted cache
and profile. The manifest binds the two cache files, not their origin.
"""

import argparse
import hashlib
import json
import os
import re
import time
from collections import Counter
from collections.abc import Iterator
from contextlib import contextmanager
from pathlib import Path
from tempfile import TemporaryFile
from typing import IO, TYPE_CHECKING, Any
from uuid import UUID

import numpy as np
from autplay.adapters.postgresql import qa167_vectors as store
from sqlalchemy import Engine, create_engine, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session

if TYPE_CHECKING or __package__:
    from . import qa167_vector as vector
else:
    import qa167_vector as vector

BATCH = 50


class CacheError(ValueError):
    """Fixed operator-facing diagnostics without any source values."""


def prepare(root: Path, profile: vector.VectorProfile, output: IO[bytes]) -> list[dict[str, str]]:
    """Stage only checked embeddings before opening the first publication transaction."""
    manifest = json.loads((root / "manifest.json").read_bytes())
    raw = (root / "rows.json").read_bytes()
    if hashlib.sha256(raw).hexdigest() != manifest["rows_sha256"]:
        raise CacheError("Invalid rows digest")
    rows = json.loads(raw)
    if (
        not isinstance(rows, list)
        or not rows
        or type(manifest["count"]) is not int
        or manifest["count"] != len(rows)
    ):
        raise CacheError("Invalid cache count")
    items = []
    seen = set()
    for row in rows:
        if not isinstance(row, list) or len(row) != 7:
            raise CacheError("Invalid cache row")
        recording, variant, digest, model = row[:4]
        key = UUID(recording)
        if key in seen or model != vector.MODEL or not re.fullmatch("[0-9a-f]{64}", digest):
            raise CacheError("Invalid recording, model or digest")
        seen.add(key)
        items.append(
            dict(
                recording_id=str(key),
                variant_id=str(UUID(variant)),
                input_sha256=digest,
                model_sha256=model,
                profile_sha256=profile.sha256,
            )
        )

    # Map the same open file whose bytes are checked. Never unpickle a cache
    # or allocate the entire library in memory. Accept both NumPy storage orders.
    with (root / "pooled.npy").open("rb") as source:
        version = np.lib.format.read_magic(source)
        header = {
            (1, 0): np.lib.format.read_array_header_1_0,
            (2, 0): np.lib.format.read_array_header_2_0,
        }[version]
        shape, fortran, dtype = header(source)
        offset = source.tell()
        if (
            shape != (len(items), sum(vector.SIZES.values()))
            or dtype != np.float32
            or source.seek(0, os.SEEK_END) != offset + len(items) * shape[1] * dtype.itemsize
        ):
            raise CacheError("Invalid feature matrix")
        matrix = np.memmap(
            source, mode="r", dtype=dtype, shape=shape, offset=offset, order="F" if fortran else "C"
        )
        for start in range(0, len(items), BATCH):
            np.save(
                output,
                vector.embed_batch(profile, matrix[start : start + BATCH]),
                allow_pickle=False,
            )
        source.seek(0)
        if hashlib.file_digest(source, "sha256").hexdigest() != manifest["pooled_sha256"]:
            raise CacheError("Invalid pooled digest")
    output.seek(0)
    return items


@contextmanager
def transaction(engine: Engine, *, write: bool) -> Iterator[Session]:
    with Session(engine) as session, session.begin():
        if not write:
            session.execute(text("SET TRANSACTION READ ONLY"))
        session.execute(text("SET LOCAL lock_timeout='2500ms'"))
        session.execute(text("SET LOCAL statement_timeout='15s'"))
        yield session


def publish(
    engine: Engine, owner: UUID, root: Path, profile: vector.VectorProfile, *, apply: bool
) -> dict[str, Any]:
    counts: Counter[str] = Counter()
    with TemporaryFile() as staging:
        items = prepare(root, profile, staging)
        for start in range(0, len(items), BATCH):
            block = np.load(staging, allow_pickle=False)
            batch = [
                {**item, "vector": values.tolist()}
                for item, values in zip(items[start : start + BATCH], block, strict=True)
            ]
            for attempt in range(6):
                try:
                    with transaction(engine, write=apply) as session:
                        result = store.publish_vectors(session, owner, batch, apply=apply)
                    counts.update(result)
                    break
                except OperationalError as error:
                    if attempt == 5 or getattr(error.orig, "sqlstate", None) not in {
                        "55P03",
                        "40P01",
                    }:
                        raise
                    counts["lock_retries"] += 1
                    time.sleep(min(5.0, 0.5 * (2**attempt)))
            if apply and start + BATCH < len(items):
                time.sleep(0.06)
    return {"mode": "apply" if apply else "preview", "total": len(items), **counts}


def run(args: argparse.Namespace, url: str) -> dict[str, Any]:
    engine = create_engine(url, hide_parameters=True, connect_args={"connect_timeout": 5})
    try:
        if args.install:
            with transaction(engine, write=True) as session:
                store.install(session)
            return {"mode": "install"}
        profile = vector.load_profile(args.profile)
        if args.neighbors is not None:
            with transaction(engine, write=False) as session:
                hits = store.neighbors(
                    session, args.owner, args.neighbors, profile.sha256, limit=10
                )
            return {
                "mode": "neighbors",
                "neighbors": [
                    {"recording_id": str(hit.recording_id), "similarity": hit.similarity}
                    for hit in hits
                ],
            }
        return publish(engine, args.owner, args.root, profile, apply=args.apply)
    finally:
        engine.dispose()


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--owner", type=UUID, required=True)
    parser.add_argument("--root", type=Path, help="Cache directory with manifest, rows and pooled")
    parser.add_argument("--profile", type=Path, help="Fitted profile.npz")
    actions = parser.add_mutually_exclusive_group()
    actions.add_argument("--install", action="store_true", help="Only install shared tables")
    actions.add_argument(
        "--apply", action="store_true", help="Commit batches of 50 (default preview)"
    )
    actions.add_argument("--neighbors", type=UUID, metavar="RECORDING", help="Return up to 10 hits")
    args = parser.parse_args(argv)
    if args.install:
        if args.root or args.profile:
            parser.error("--install does not accept a cache or profile")
    elif not args.profile or bool(args.root) != (args.neighbors is None):
        parser.error("Supply --profile and either --root or --neighbors RECORDING")
    url, file = os.getenv("AUTPLAY_DATABASE_URL"), os.getenv("AUTPLAY_DATABASE_URL_FILE")
    if bool(url) == bool(file):
        parser.error("Configure precisely one database URL source")
    try:
        result = run(args, url or Path(str(file)).read_text().strip())
        print(json.dumps(result, allow_nan=False))
    except CacheError as error:
        parser.exit(1, f"QA167 cache rejected ({error})\n")
    except Exception as error:
        # A driver error may contain a DSN, an identifier, or SQL parameters.
        parser.exit(1, f"QA167 operation failed ({type(error).__name__})\n")


if __name__ == "__main__":
    main()
