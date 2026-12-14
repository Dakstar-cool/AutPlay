import json
import unittest

from scripts import wave_skip_review


def snapshot(revision=7, source="inferred", version=6):
    return {"revision": revision, "source": source, "version": version}


def event(n, played=2000, reason="MANUAL_NEXT", **options):
    return {
        "event_id": f"event-{n}",
        "session_id": f"session-{n}",
        "track_id": "t",
        "activity": "calm",
        "reason": reason,
        "played_ms": played,
        "duration_ms": 100_000,
        "excluded": False,
        "selection": snapshot(),
        "start": snapshot(),
        **options,
    }


def review(*events):
    return wave_skip_review.review({"events": list(events)})


class WaveSkipReviewTest(unittest.TestCase):
    def test_replays_and_private_veto_are_order_independent(self):
        rows = [
            event(1),
            event(1),
            event(2),
            event(2, 3000),
            event(2, excluded=True, track_id="private"),
            event(3),
            event(4, 70_000, "AUTO", activity="energy"),
        ]
        result = review(*rows)
        self.assertEqual(result, review(*reversed(rows)))
        self.assertEqual((result["excluded_events"], result["replays"]), (1, 1))
        self.assertNotIn("private", json.dumps(result))
        self.assertEqual(
            result["review_candidates"],
            [{"track_id": "t", "activity": "calm", "other_activity": "energy", "version": 6}],
        )
        with self.assertRaises(ValueError):
            review(event(1), event(1, 3000))

    def test_activity_thresholds_errors_and_clock(self):
        report = review(
            event(1, 0),
            event(2, 9999, duration_ms=None),
            event(3, 10_000, duration_ms=None),
            event(4, 69_999, session_id="session-2"),
            event(5, 70_000),
            event(6, 7000, duration_ms=10_000),
            event(7, 1000, "SLEEP_TIMER"),
            event(8, 2000, "EXIT"),
            event(9, 5000, "ERROR"),
            event(10, 69_999, "AUTO"),
        )
        self.assertEqual(report["errors"], 1)
        (row,) = report["groups"]
        self.assertEqual((row["starts"], row["manual"], row["manual_zero_ms"]), (8, 5, 1))
        self.assertEqual((row["played_ms"], row["long_auto"]), (239_997, 0))
        self.assertEqual(row["manual_per_start"], 5 / 8)
        self.assertEqual((row["penalized"], row["late"], row["unscored_manual"]), (2, 2, 1))
        self.assertEqual((row["sessions"], row["manual_sessions"]), (7, 4))
        self.assertEqual(row["penalized_sessions"], 1)
        self.assertFalse(row["repeated_penalized"])
        self.assertIsNone(review(event(1, 0))["groups"][0]["manual_per_start"])

    def test_changed_or_missing_snapshot_never_scores_a_version(self):
        for start, issue in (
            (None, "missing_snapshot"),
            (snapshot(revision=8), "revision_changed"),
            (snapshot(version=5), "version_changed"),
            (snapshot(source="file", version=None), "source_changed"),
        ):
            with self.subTest(issue=issue):
                row = review(event(1, start=start))["groups"][0]
                self.assertIn(issue, row["issues"])
                self.assertIsNone(row["version"])
        for source in ("file", "explicit", "absent", "unknown", "inferred"):
            value = snapshot(source=source, version=None)
            row = review(event(1, selection=value, start=value))["groups"][0]
            self.assertEqual(row["source"], source)
            self.assertIsNone(row["version"])
            if source == "inferred":
                self.assertEqual(row["issues"], ["unknown_version"])

    def test_no_candidate_for_late_skips_same_session_or_unrelated_auto(self):
        auto = event(3, 95_000, "AUTO", activity="energy")
        for a, b, contrast in (
            (event(1, 99_000), event(2, 99_000), auto),
            (event(1), event(2, session_id="session-1"), auto),
            (event(1), event(2), dict(auto, activity="calm")),
            (event(1), event(2), dict(auto, track_id="another")),
            (event(1), event(2), dict(auto, excluded=True)),
            (event(1), event(2), dict(auto, played_ms=69_999)),
            (
                event(1),
                event(2),
                dict(auto, selection=snapshot(version=5), start=snapshot(version=5)),
            ),
        ):
            self.assertEqual(review(a, b, contrast)["review_candidates"], [])

    def test_wave_totals_count_sessions_across_tracks_without_mixing_versions(self):
        old = snapshot(version=5)
        data = review(
            event(1),
            event(2, session_id="session-1", track_id="u"),
            event(3, 10_000, "EXIT", start=old, selection=old),
            event(4, start=None),
            event(5, 8000, "SLEEP_TIMER", activity="sleep"),
        )
        calm, sleep = data["activities"]
        self.assertEqual((calm["starts"], calm["sessions"], calm["manual"]), (4, 3, 3))
        self.assertEqual(sleep["manual_per_start"], 0)
        self.assertEqual(
            [(r["activity"], r["version"], r["starts"]) for r in data["models"]],
            [("calm", 5, 1), ("calm", 6, 2), ("sleep", 6, 1)],
        )
        with self.assertRaises(ValueError):
            review(event(1), event(2, session_id="session-1", activity="sleep"))

    def test_invalid_input_and_duplicate_keys(self):
        for bad in (
            event(1, excluded=0),
            event(1, duration_ms=0),
            event(1, -1),
            event(1, True),
            event(1, reason=""),
            event(1, reason="AUT0"),
            event(1, activity="Calm"),
            event(1, event_id="e "),
            event(1, start=snapshot(revision=2**53)),
            event(1, session_id=" "),
            event(1, extra=True),
            event(1, selection=snapshot(source="file")),
            event(1, start=snapshot(version=True)),
            event(1, start=snapshot(revision=-1)),
            event(1, selection={"version": 6}),
        ):
            with self.assertRaises(ValueError):
                review(bad)
        with self.assertRaises(ValueError):
            json.loads('{"events":[],"events":[]}', object_pairs_hook=wave_skip_review._unique)
