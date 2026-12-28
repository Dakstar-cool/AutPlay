import hashlib
import json
import unittest
from pathlib import Path

from scripts import pulse_palette as pulse

FIXTURE = Path("apps/android/src/testDebug/resources/pulse-palette-v1.jsonl")


def scores(*leaders):
    data = [0] * pulse.WIDTH
    for key in leaders:
        i = pulse.KEYS.index(key) * 2
        data[i : i + 2] = [800_000, 800_000]
    return data


def sample():
    axes = 2 * (len(pulse.MOODS) + len(pulse.ACTIVITIES))
    header = {
        "version": 1,
        "granted": True,
        "owner_sha256": hashlib.sha256(b"scope").hexdigest(),
        "model": "synthetic-paired-v1",
        "issued_ms": 20,
        "expires_ms": 40,
        "labels": pulse.KEYS,
        "centers": [0.0] * axes,
        "scales": [1.0] * axes,
    }
    peak = scores("happy", "dance", "genre:rock")
    mean = scores("calm", "sleep", "genre:hip_hop")
    mean[6:8] = [500_000, 500_000]
    track = {
        "track": "t",
        "revision": 7,
        "updated_ms": 42,
        "duration_ms": 25_000,
        "scores": [peak.copy() for _ in range(3)] + [mean.copy()],
        "mean": mean,
    }
    return header, track


def run(header, *tracks):
    return pulse.export(map(json.dumps, [header, *tracks]))


def report(header, track):
    return json.loads(run(header, track).splitlines()[1])


class PulsePaletteTest(unittest.TestCase):
    def test_android_snapshot(self):
        meta, track = sample()
        data = run(meta, track)
        self.assertEqual(data, FIXTURE.read_text(encoding="utf-8").encode())
        row = report(meta, track)
        self.assertEqual(row["hits"], [3] * 7)
        self.assertEqual(row["mean_hits"], [1] * 7)
        self.assertTrue(row["agreed"])

    def test_joint_support_uses_the_mood_peak_and_keeps_each_pair_separate(self):
        meta, track = sample()
        track["scores"][1] = scores("happy", "dance", "genre:pop")
        track["scores"][1][4:6] = [700_000, 700_000]
        row = report(meta, track)
        self.assertEqual(row["peak"], ["happy", "dance", "genre:rock"])
        self.assertEqual(row["hits"], [3, 3, 3, 2, 2, 2, 2])
        self.assertTrue(row["agreed"])
        track["scores"][1][4:6] = [800_000, 800_000]
        self.assertFalse(report(meta, track)["agreed"])

    def test_no_agreement_when_one_description_disagrees_or_an_axis_ties(self):
        meta, track = sample()
        for row in track["scores"][:3]:
            row[4:6] = [900_000, 100_000]
            row[1] = row[3] = row[7] = 200_000
        track["scores"][-1] = track["scores"][0].copy()
        self.assertFalse(report(meta, track)["agreed"])
        track["scores"] = [scores("happy", "calm", "sleep", "genre:pop")] * 4
        row = report(meta, track)
        self.assertFalse(row["agreed"])
        self.assertEqual(row["hits"], [0, 4, 0, 4, 0, 4, 0])

    def test_rejects_mismatched_calibration_incomplete_windows_or_duplicate_tracks(self):
        meta, track = sample()
        for change in (
            lambda m, t: m.update(granted=False),
            lambda m, t: m.update(labels=list(reversed(m["labels"]))),
            lambda m, t: m["scales"].__setitem__(0, 0),
            lambda m, t: t["scores"].pop(),
            lambda m, t: t["mean"].pop(),
            lambda m, t: t["scores"][0].__setitem__(0, 1_000_001),
            lambda m, t: m.update(expires_ms=19),
        ):
            meta, track = sample()
            change(meta, track)
            with self.assertRaises(ValueError):
                run(meta, track)
        meta, track = sample()
        with self.assertRaises(ValueError):
            run(meta, track, track)
