"""Calibrate QA167 on local feature caches, without using feedback as a sound label."""

from __future__ import annotations

import argparse
import hashlib
import json
import time
from itertools import pairwise
from pathlib import Path
from typing import TYPE_CHECKING, Any

import numpy as np
import torch

if TYPE_CHECKING or __package__:
    from . import qa167_vector as vector
else:
    import qa167_vector as vector

BLOCKS = list(vector.SIZES)
SEED = 1671110


def partition(artist: str) -> int:
    """Hold out entire normalized credits. No artist from the test split affects fitting."""
    # Uncredited recordings are unique distractors. Never use them to estimate
    # normalization, form positive pairs or train on a spurious shared artist.
    if artist.startswith("uncredited/"):
        return 1
    bucket = int(hashlib.sha256(("qa167/1/" + artist).encode()).hexdigest()[:12], 16) % 10
    return 0 if bucket < 6 else (1 if bucket < 8 else 2)


def grid() -> Any:
    """Block-level baselines, pairwise blends and seeded sparse weighted cosine candidates."""
    rng = np.random.default_rng(SEED)
    dim = np.array(list(vector.SIZES.values()))
    eye = np.eye(len(BLOCKS))
    rows = list(eye)
    for i in range(len(eye)):
        for j in range(i):
            for alpha in (0.25, 0.5, 0.75):
                rows.append(eye[i] * alpha + eye[j] * (1 - alpha))
    for _ in range(260):
        ids = rng.choice(len(dim), int(rng.integers(3, 6)), replace=False)
        if dim[ids].sum() > 4096:
            continue
        row = np.zeros(len(dim))
        row[ids] = rng.integers(1, 16, len(ids))
        rows.append(row / row.sum())
    return np.array(rows, np.float32)


def fitting(raw: Any, mask: Any) -> tuple[Any, Any]:
    """Estimate per-coordinate location and spread only on training examples."""
    values = raw[mask]
    if not len(values) or not np.isfinite(values).all():
        raise ValueError("Invalid training subset")
    center = values.mean(0, dtype=np.float64).astype(np.float32)
    scale = values.std(0, dtype=np.float64).astype(np.float32)
    scale[scale < 1e-6] = 1
    # Retain CLAP's own angular geometry.
    center[:512] = 0
    scale[:512] = 1
    return center, scale


def rank_scores(matches: Any) -> tuple[Any, Any, Any]:
    hit = matches.any(-1).float()
    top = matches[..., 0].float()
    rr = (matches.float() / torch.arange(1, 11, device=matches.device)).amax(-1)
    return hit, top, rr


def weights_dict(weights: Any) -> dict[str, float]:
    return {k: float(v) for k, v in zip(BLOCKS, weights, strict=True) if v > 0}


def paired_results(artists: Any, mask: Any, qa: Any, old: Any) -> dict[str, Any]:
    """Keep the two rankings paired. Resample whole artist credits for uncertainty."""
    who = artists[mask]
    if not len(who) or np.any(qa[mask] < 0) or np.any(old[mask] < 0):
        raise ValueError("Missing paired ranking")
    _, ids, counts = np.unique(who, return_inverse=True, return_counts=True)
    stats: dict[str, Any] = {}
    hits = []
    for name, ranking in (("qa_shared", qa), ("old", old)):
        credits = artists[ranking[mask]]
        same = credits == who[:, None]
        hits.append(same.any(1).astype(int))
        stats[name] = dict(
            other_artists_slots=float((~same).sum(1).mean()),
            distinct_artists=float(np.mean([len(set(row)) for row in credits])),
        )
    diff = hits[0] - hits[1]
    per_artist = np.bincount(ids, weights=diff) / counts
    rng = np.random.default_rng(SEED)
    samples = np.concatenate(
        [rng.choice(per_artist, (200, len(counts)), replace=True).mean(1) for _ in range(50)]
    )
    stats.update(
        qa_only=int((diff > 0).sum()),
        old_only=int((diff < 0).sum()),
        artist_wins=int((per_artist > 0).sum()),
        artist_losses=int((per_artist < 0).sum()),
        artist_ties=int((per_artist == 0).sum()),
        macro_delta=float(per_artist.mean()),
        macro_delta_ci95=np.quantile(samples, [0.025, 0.975]).tolist(),
        overlap=float(
            np.mean([len(set(x) & set(y)) for x, y in zip(qa[mask], old[mask], strict=True)])
        ),
    )
    return stats


class Study:
    def __init__(self, path: Path, device: str) -> None:
        self.rows = json.loads((path / "rows.json").read_text())
        self.raw = np.load(path / "pooled.npy", mmap_mode="r", allow_pickle=False)
        self.old = np.load(path / "old.npy", allow_pickle=False)
        n = len(self.rows)
        if self.raw.shape != (n, sum(vector.SIZES.values())) or self.old.shape != (n, 512):
            raise ValueError("Mismatched data")
        if not np.isfinite(self.old).all() or len({r[2] for r in self.rows}) != n:
            raise ValueError("Invalid baseline or duplicate file")
        if any(len(r) != 7 or r[3] != vector.MODEL or r[-1] not in ("f", "t") for r in self.rows):
            raise ValueError("Wrong QA167 source")
        self.device = device
        self.visible = np.array([r[-1] == "f" for r in self.rows])
        self.split = np.array([partition(r[4]) for r in self.rows])
        self.center, self.scale = fitting(self.raw, self.visible & (self.split == 0))
        self.credits = np.unique([r[4] for r in self.rows], return_inverse=True)[1]
        titles = np.unique([r[5] for r in self.rows], return_inverse=True)[1]
        self.actor = torch.as_tensor(self.credits, device=device)
        self.title = torch.as_tensor(titles, device=device)
        self.shared = self.visible & (np.linalg.norm(self.old, axis=1) > 0)
        self.eligible = {}
        for name, mask in (("visible", self.visible), ("shared", self.shared)):
            unique = np.unique(np.stack((self.credits[mask], titles[mask]), 1), axis=0)
            counts = np.bincount(unique[:, 0], minlength=int(self.credits.max() + 1))
            self.eligible[name] = mask & (counts[self.credits] >= 2)

    def index(self, mask: Any) -> Any:
        return torch.as_tensor(np.flatnonzero(mask), device=self.device)

    def check_gallery(self, gallery: Any) -> None:
        # Masked -inf values would otherwise be returned by topk as valid matches.
        if len(gallery) < 11 or len(gallery) - int(torch.bincount(self.title[gallery]).max()) < 10:
            raise ValueError("Fewer than ten candidates after excluding matching titles")

    def shortlist(
        self, blocks: list[Any], queries: Any, gallery: Any, options: Any
    ) -> list[dict[str, Any]]:
        if not len(queries):
            raise ValueError("Insufficient calibration examples")
        self.check_gallery(gallery)
        # Give each artist the same total weight even when it has a large discography.
        who = self.actor[queries]
        factors = torch.bincount(who)[who].float().reciprocal()
        factors /= factors.sum()
        config = torch.as_tensor(options, device=self.device)
        results = torch.zeros((len(options), 3), device=self.device)
        for start in range(0, len(queries), 512):
            q = queries[start : start + 512]
            dots = torch.empty((len(blocks), len(q), len(gallery)), device=self.device)
            for k, block in enumerate(blocks):
                torch.mm(block[q], block[gallery].T, out=dots[k])
            equal = self.title[q, None] == self.title[gallery][None, :]
            for i in range(0, len(options), 6):
                out = (config[i : i + 6] @ dots.flatten(1)).reshape(-1, len(q), len(gallery))
                out.masked_fill_(equal[None, :, :], -torch.inf)
                top = gallery[out.topk(10, dim=2).indices]
                hits = rank_scores(self.actor[top] == self.actor[q][None, :, None])
                results[i : i + 6] += torch.stack(
                    [x @ factors[start : start + len(q)] for x in hits], 1
                )
                del out
            del dots
            if self.device == "cuda":
                torch.cuda.synchronize()
                time.sleep(0.06)
        stats = []
        for i, (h, t, r) in enumerate(results.cpu().tolist()):
            stats.append(
                dict(
                    index=i,
                    objective=0.6 * h + 0.25 * t + 0.15 * r,
                    macro10=h,
                    macro1=t,
                    macro_mrr=r,
                    weights=weights_dict(options[i]),
                )
            )
        return sorted(stats, key=lambda x: -x["objective"])

    def optimize(self, report: dict[str, Any]) -> Any:
        normalized = np.empty(self.raw.shape, np.float32)
        for start in range(0, len(normalized), 256):
            where = slice(start, start + 256)
            normalized[where] = vector.components(self.raw[where], self.center, self.scale)
        spans = np.cumsum([0, *vector.SIZES.values()]).tolist()
        blocks = [
            torch.as_tensor(np.ascontiguousarray(normalized[:, a:b]), device=self.device)
            for a, b in pairwise(spans)
        ]
        del normalized
        options = grid()
        mask = self.eligible["visible"] & (self.split == 0)
        rng = np.random.default_rng(SEED)
        anchors = np.flatnonzero(mask)
        rng.shuffle(anchors)
        # One random title per artist first, then fill up to 2048 with shuffled anchors.
        seen = set()
        train = []
        for i in anchors.tolist():
            if self.credits[i] not in seen:
                train.append(i)
                seen.add(self.credits[i])
        first = set(train)
        train.extend(i for i in anchors.tolist() if i not in first)
        q = torch.as_tensor(train[:2048], device=self.device)
        print("calibrating", len(options), len(q), flush=True)
        a = self.shortlist(blocks, q, self.index(self.visible & (self.split == 0)), options)
        report["grid"] = len(options)
        report["train_queries"] = len(q)
        report["train"] = a[:10]
        # Refine the leading configurations without using validation or test labels.
        refined = [options[x["index"]] for x in a[:18]]
        for x in a[:8]:
            current = options[x["index"]]
            for base in np.eye(len(BLOCKS)):
                for t in (0.1, 0.2):
                    mix = (1 - t) * current + t * base
                    if np.sum(np.array(list(vector.SIZES.values()))[mix > 0]) <= 4096:
                        refined.append(mix)
        fine = np.unique(np.array(refined, np.float32), axis=0)
        b = self.shortlist(blocks, q, self.index(self.visible & (self.split == 0)), fine)
        report["refined"] = len(fine)
        report["refit"] = b[:10]
        choices = np.unique(
            np.stack(
                [options[x["index"]] for x in a[:12]]
                + [fine[x["index"]] for x in b[:16]]
                + list(options[: len(BLOCKS)])
            ),
            axis=0,
        )
        valid = self.index(self.eligible["visible"] & (self.split == 1))
        print("validating", len(choices), len(valid), flush=True)
        c = self.shortlist(blocks, valid, self.index(self.visible & (self.split != 2)), choices)
        report["validation_queries"] = len(valid)
        report["validation"] = c
        return choices[c[0]["index"]]

    def evaluate(self, matrix: Any, mask: Any) -> tuple[Any, dict[str, Any]]:
        gallery = self.index(mask)
        self.check_gallery(gallery)
        matrix = torch.as_tensor(matrix, device=self.device)
        matrix = torch.nn.functional.normalize(matrix[gallery], dim=1)
        title = self.title[gallery]
        top = np.full((len(self.rows), 10), -1, dtype=np.int32)
        for start in range(0, len(gallery), 256):
            where = slice(start, start + 256)
            scores = matrix[where] @ matrix.T
            scores.masked_fill_(title[where, None] == title[None, :], -torch.inf)
            chosen = gallery[scores.topk(10, dim=1).indices]
            top[gallery[where].cpu().numpy()] = chosen.cpu().numpy()
        results = {}
        if np.array_equal(mask, self.shared):
            eligible = self.eligible["shared"]
        elif np.array_equal(mask, self.visible):
            eligible = self.eligible["visible"]
        else:
            raise ValueError("Unknown evaluation subset")
        for name, subset in (("test", eligible & (self.split == 2)), ("all", eligible)):
            if not np.any(subset):
                raise ValueError("Insufficient independent examples")
            matches = self.credits[top[subset]] == self.credits[subset, None]
            hit = matches.any(1)
            reciprocal = (matches / np.arange(1, 11)).max(1)
            ids = self.credits[subset]
            inv = 1.0 / np.bincount(ids)[ids]
            results[name] = dict(
                n=len(hit),
                artists=len(np.unique(ids)),
                hits=int(hit.sum()),
                hit10=float(hit.mean()),
                hit1=float(matches[:, 0].mean()),
                mrr=float(reciprocal.mean()),
                macro10=float(np.average(hit, weights=inv)),
                macro1=float(np.average(matches[:, 0], weights=inv)),
                macro_mrr=float(np.average(reciprocal, weights=inv)),
            )
        return top, results

    def run(self, output: Path) -> None:
        start = time.monotonic()
        report: dict[str, Any] = {
            "rows": len(self.rows),
            "visible": int(self.visible.sum()),
            "shared": int(self.shared.sum()),
            "seed": SEED,
        }
        weights = self.optimize(report)
        fn = output / "profile.npz"
        np.savez(
            fn,
            format=vector.FORMAT,
            model=vector.MODEL,
            weights=weights,
            center=self.center,
            scale=self.scale,
        )
        profile = vector.load_profile(fn)
        report.update(
            profile=profile.sha256, dimension=profile.dimension, weights=weights_dict(weights)
        )
        print("frozen", report["weights"], profile.dimension, flush=True)
        if self.device == "cuda":
            torch.cuda.empty_cache()
        points = np.lib.format.open_memmap(
            output / "vectors.npy",
            mode="w+",
            shape=(len(self.rows), profile.dimension),
            dtype=np.float32,
        )
        for start_idx in range(0, len(points), 128):
            where = slice(start_idx, start_idx + 128)
            points[where] = vector.embed_batch(profile, self.raw[where])
        points.flush()
        common = {}
        for name, mat, mask in (
            ("qa_shared", points, self.shared),
            ("old", self.old, self.shared),
            ("qa", points, self.visible),
        ):
            ranking, results = self.evaluate(mat, mask)
            np.save(output / (name + ".npy"), ranking, allow_pickle=False)
            if name in ("qa_shared", "old"):
                common[name] = ranking
            report[name] = results
            print(name, results["test"], flush=True)
        report["paired"] = paired_results(
            self.credits,
            self.eligible["shared"] & (self.split == 2),
            common["qa_shared"],
            common["old"],
        )
        if self.device == "cuda":
            report["peak_mib"] = round(torch.cuda.max_memory_allocated() / 2**20, 2)
        report["elapsed"] = round(time.monotonic() - start, 2)
        tmp = output / "report.tmp"
        tmp.write_text(json.dumps(report, indent=2, allow_nan=False))
        tmp.replace(output / "report.json")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("inputs", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--device", choices=("cpu", "cuda"), default="cpu")
    args = parser.parse_args()
    info = json.loads((args.inputs / "manifest.json").read_bytes())
    for name in ("rows.json", "pooled.npy", "old.npy"):
        with (args.inputs / name).open("rb") as stream:
            if (
                hashlib.file_digest(stream, "sha256").hexdigest()
                != info[Path(name).stem + "_sha256"]
            ):
                raise ValueError("Invalid calibration input digest")
    args.output.mkdir(mode=0o700, parents=True, exist_ok=False)
    torch.set_num_threads(2)
    torch.set_float32_matmul_precision("highest")
    with torch.inference_mode():
        Study(args.inputs, args.device).run(args.output)


if __name__ == "__main__":
    main()
