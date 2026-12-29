import json
import unittest
from pathlib import Path

from scripts.qa.voice_wait import summarize


def wait(**overrides):
    return {
        "scene": "vocals",
        "limit_ms": 30_000,
        "reason": "timeout",
        "stop_ms": 30_000,
        "released_ms": 30_000,
        "wakes_after_stop": 0,
        "unexpected_restarts": 0,
        **overrides,
    }


def period(used):
    return {"start_uah": 1000, "end_uah": 1000 - used, "charging": False}


def pair(**overrides):
    return {
        "scene": "instrumental",
        "limit_ms": 30_000,
        "duration_ms": 36_000,
        "baseline": period(10),
        "voice": period(30),
        **overrides,
    }


def group(*waits, pairs=None):
    data = {"source": "observations", "waits": list(waits), "battery_pairs": pairs or []}
    return summarize(data)["groups"][0]


class VoiceWaitTest(unittest.TestCase):
    def test_example_stays_an_event_fixture_with_no_measured_release_or_charge(self):
        fixture = Path(__file__).parents[2] / "scripts/qa/fixtures/voice_wait.json"
        result = summarize(json.loads(fixture.read_text(encoding="utf-8")))
        self.assertEqual(result["source"], "fixture")
        self.assertEqual([g["false_wakes"] for g in result["groups"]], [0, 1])
        for item in result["groups"]:
            self.assertEqual(item["release_unverified"], 1)
            self.assertIsNone(item["median_extra_mah_per_hour"])

    def test_denominator_uses_observed_exposure_without_tail_after_wake_or_cancel(self):
        result = group(
            wait(),
            wait(reason="wake", stop_ms=10_000, released_ms=10_025),
            wait(reason="button", stop_ms=20_000, released_ms=20_010),
        )
        self.assertEqual(result["exposure_ms"], 60_000)
        self.assertEqual(result["false_wakes"], 1)
        self.assertEqual(result["false_wakes_per_hour"], 60)
        self.assertEqual(result["max_release_delay_ms"], 25)
        self.assertIsNone(result["median_extra_mah_per_hour"])

    def test_late_wake_after_release_uses_deadline_for_delay(self):
        result = group(wait(reason="wake", stop_ms=30_100, released_ms=30_005))
        self.assertEqual(result["exposure_ms"], 30_000)
        self.assertEqual(result["late_wakes"], 1)
        self.assertEqual(result["false_wakes"], 0)
        self.assertEqual(result["max_release_delay_ms"], 5)
        with self.assertRaises(ValueError):
            group(wait(reason="wake", stop_ms=30_100, released_ms=29_999))

    def test_expiry_and_missing_evidence_are_not_successes(self):
        result = group(
            wait(reason="wake", released_ms=None),
            wait(reason="screen", wakes_after_stop=2, unexpected_restarts=1, released_ms=None),
        )
        self.assertEqual(result["false_wakes"], 0)
        self.assertEqual(result["late_wakes"], 3)
        self.assertEqual(result["unexpected_restarts"], 1)
        self.assertEqual(result["release_unverified"], 2)
        self.assertIsNone(result["max_release_delay_ms"])

    def test_variants_and_scenes_do_not_mix(self):
        waits = [
            wait(),
            wait(scene="quiet"),
            wait(limit_ms=120_000, stop_ms=120_000, released_ms=120_000),
        ]
        result = summarize({"source": "fixture", "waits": waits, "battery_pairs": []})
        self.assertEqual(result["source"], "fixture")
        self.assertEqual(len(result["groups"]), 3)
        self.assertTrue(all(g["waits"] == 1 for g in result["groups"]))

    def test_paired_charge_deltas_keep_sign_and_normalize_by_pair_duration(self):
        result = group(
            pairs=[
                pair(),
                pair(voice=period(5)),
                pair(duration_ms=72_000),
                pair(voice=period(0)),
                pair(voice=period(-10)),
                pair(baseline={**period(2), "charging": True}),
                pair(voice={**period(1), "end_uah": None}),
            ]
        )
        self.assertEqual(result["usable_pairs"], 3)
        self.assertEqual(result["excluded_pairs"], 4)
        self.assertEqual(result["median_extra_mah_per_hour"], 1)
        self.assertIsNone(result["false_wakes_per_hour"])
        self.assertLess(group(pairs=[pair(voice=period(5))])["median_extra_mah_per_hour"], 0)
        self.assertIsNone(group(pairs=[pair(voice=period(0))])["median_extra_mah_per_hour"])

    def test_rejects_bad_order_unexpected_fields_and_fixture_battery_reports(self):
        for trial in (
            wait(released_ms=29_999),
            wait(stop_ms=30_001),
            wait(reason="unknown"),
            wait(scene="other"),
            wait(transcript="test"),
            wait(wakes_after_stop=-1),
            wait(unexpected_restarts=True),
            wait(limit_ms=0),
        ):
            with self.subTest(trial=trial), self.assertRaises(ValueError):
                group(trial)
        with self.assertRaises(ValueError):
            summarize({"source": "fixture", "waits": [], "battery_pairs": [pair()]})
        with self.assertRaises(ValueError):
            group(pairs=[pair(duration_ms=0)])
        with self.assertRaises(ValueError):
            group(pairs=[pair(voice={**period(10), "charging": None})])
