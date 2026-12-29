"""Stream trusted QA167 result directories into qa167_import.py, without audio or filenames."""

import argparse
import hashlib
import json
from pathlib import Path
from typing import TextIO


def write_scores(roots: list[Path], stream: TextIO) -> None:
    header = None
    count = 0
    for root in roots:
        runtime = json.loads((root / "runtime.json").read_bytes())
        current = {key: runtime[key] for key in ("bundle", "confirm")}
        if header is None:
            header = current
            print(json.dumps(header), file=stream)
        if current != header:
            raise ValueError("Mixed QA167 bundles")
        for path in sorted((root / "scores").glob("*/*.json")):
            item = json.loads(path.read_bytes())
            with path.with_suffix(".npz").open("rb") as source:
                checksum = hashlib.file_digest(source, "sha256").hexdigest()
            if item["input_sha256"] != path.stem or item["features_sha256"] != checksum:
                raise ValueError("QA167 source mismatch")
            row = {
                k: item[k]
                for k in (
                    "recording_id",
                    "variant_id",
                    "input_sha256",
                    "manifest_sha256",
                    "confirmed",
                )
            }
            row["analysis_mode"] = item.get("analysis_mode", "full")
            row["profiles"] = {"priority": item["profiles"]["priority"]}
            print(json.dumps(row, separators=(",", ":"), allow_nan=False), file=stream)
            count += 1
    print(json.dumps({"count": count}), file=stream)


if __name__ == "__main__":
    import sys

    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("results", type=Path, nargs="+")
    write_scores(parser.parse_args().results, sys.stdout)
