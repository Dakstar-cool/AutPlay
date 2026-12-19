import unittest

from scripts import mood_timeline as timeline


def sample():
    rows = [
        {
            "start_ms": start,
            "end_ms": end,
            "scores": dict(zip(("sad", "dance", "pop"), scores, strict=True)),
        }
        for (start, end), scores in zip(
            timeline.windows(20000, 5000),
            ((1, 0, 0.8), (0, 0, 0.7), (0, 1, 0.9)),
            strict=True,
        )
    ]
    return {
        "version": "fixture",
        "hop_ms": 5000,
        "thresholds": {"sad": 0.6, "dance": 0.7, "pop": 0.7},
        "combinations": [["sad", "dance"], ["sad", "dance", "pop"]],
        "tracks": [
            {
                "track_id": "track",
                "variant_id": "variant",
                "duration_ms": 20000,
                "explicit_genres": ["pop"],
                "baseline": {"sad": 0.9, "dance": 0.7, "pop": 0.8},
                "windows": rows,
            }
        ],
    }


class MoodTimelineTest(unittest.TestCase):
    def test_partition(self):
        for duration in [1, 9999, 10000, 10001, 319999, 320000, 320001, 650123]:
            for hop in (5000, 10000):
                pages = list(timeline.batches(duration, hop))
                self.assertTrue(all(0 < len(page) <= 32 for page in pages))
                self.assertEqual(pages[-1][-1][1], duration)
                self.assertEqual(
                    [start for page in pages for start, _ in page],
                    list(range(0, max(1, duration - 10000 + hop), hop)),
                )
                if duration > 320000:
                    self.assertGreater(len(pages), 1)

    def test_overlap_is_not_a_joint_hit(self):
        report = timeline.evaluate(sample())
        t = report["tracks"][0]
        self.assertEqual(t["classes"]["sad"]["mean"], 0.375)
        self.assertEqual(t["classes"]["dance"]["max_start_ms"], 10000)
        self.assertEqual(t["classes"]["dance"]["p95"], 1)
        self.assertEqual(t["classes"]["pop"]["above_ms"], 20000)
        self.assertEqual(t["classes"]["sad"]["fraction"], 0.5)
        for group in t["combinations"]:
            self.assertIsNone(group["first_joint_ms"])
            self.assertEqual(group["max_min"], 0)
            self.assertTrue(group["baseline_hit"])

    def test_joint_hits_get_one_vote(self):
        data = sample()
        rows = data["tracks"][0]["windows"]
        rows[0]["scores"].update(dance=0.8, pop=0.1)
        rows[1]["scores"].update(sad=0.9, dance=0.9)
        report = timeline.evaluate(data)
        pair, triple = report["tracks"][0]["combinations"]
        self.assertEqual(pair["first_joint_ms"], 0)
        self.assertEqual(triple["first_joint_ms"], 5000)
        self.assertEqual(triple["max_min"], 0.7)
        self.assertEqual([v["joint"] for v in report["votes"]], [1, 1])

    def test_incomplete_or_incomparable_evidence_is_rejected(self):
        for invalid in (
            lambda d: d["tracks"].extend(sample()["tracks"]),
            lambda d: d["combinations"].append(["dance", "sad"]),
            lambda d: d["tracks"][0]["windows"].pop(),
            lambda d: d["tracks"][0]["windows"][1].update(start_ms=5001),
            lambda d: d["tracks"][0]["windows"][1]["scores"].update(sad=float("nan")),
            lambda d: d["tracks"][0]["windows"][1]["scores"].pop("pop"),
            lambda d: d.update(version=""),
        ):
            data = sample()
            invalid(data)
            with self.assertRaises(ValueError):
                timeline.evaluate(data)
