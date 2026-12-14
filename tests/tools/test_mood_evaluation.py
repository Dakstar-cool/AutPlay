import json
import unittest

from scripts import mood_evaluation as mood


def item(track, *artists):
    return {"track_id": track, "artist_ids": list(artists)}


def votes(calm=None, energy=None, running=None):
    return {"calm": calm, "energy": energy, "running": running}


class MoodEvaluationTest(unittest.TestCase):
    def setUp(self):
        self.split = {
            "tuning": [item("t", "1", "2")],
            "control": [item(k, "3", "4/5") for k in "abcdef"],
        }
        self.model = {
            "version": 6,
            "predictions": {
                "a": ["calm", "energy", "running"],
                "b": ["calm"],
                "c": [],
                "d": ["sleep"],
                "e": ["calm"],
            },
        }
        self.ratings = {
            "a": votes(True, False, None),
            "b": votes(False, True),
            "c": votes(True),
            "d": votes(True),
            "f": votes(True),
        }

    def report(self):
        return mood.evaluate(self.split, self.model, self.ratings)

    def test_denominators_and_errors(self):
        result = self.report()
        self.assertEqual(result["control_tracks"], 6)
        self.assertEqual(result["control_artists"], 2)
        self.assertEqual(result["missing_analysis"], ["f"])
        self.assertEqual(result["empty_predictions"], ["c"])
        self.assertEqual(result["analysis_coverage"], 5 / 6)
        self.assertEqual(result["any_label_coverage"], 4 / 6)
        self.assertEqual(result["target_coverage"], 3 / 6)
        calm = result["categories"]["calm"]
        self.assertEqual(calm["coverage"], 3 / 6)
        self.assertEqual(calm["reviewed"], 5)
        self.assertEqual(calm["comparable"], 4)
        self.assertEqual(calm["assigned_without_review"], 1)
        self.assertEqual(calm["positive_without_analysis"], 1)
        self.assertEqual((calm["tp"], calm["fp"], calm["fn"]), (1, 1, 2))
        self.assertEqual(calm["precision"], 1 / 2)
        self.assertEqual(calm["recall"], 1 / 3)
        self.assertEqual(calm["false_positive_ids"], ["b"])
        self.assertEqual(calm["false_negative_ids"], ["c", "d"])
        self.assertEqual(result["categories"]["energy"]["precision"], 0)
        self.assertEqual(result["categories"]["energy"]["recall"], 0)
        running = result["categories"]["running"]
        self.assertIsNone(running["precision"])
        self.assertIsNone(running["recall"])

    def test_rejects_repeated_tracks_and_shared_guests(self):
        invalid = (
            item("a", "6"),
            item("t", "6"),
            item("g", "6", "2"),
            item("g"),
            item("g", None),
            item("g", "6", "6"),
            item("g", "4\n5"),
        )
        for row in invalid:
            with self.subTest(row=row), self.assertRaises(ValueError):
                split = {**self.split, "control": [*self.split["control"], row]}
                mood.evaluate(split, self.model, self.ratings)

    def test_unknown_id_or_vote_and_invalid_predictions(self):
        for labels in (["typo"], ["calm", "calm"], None, "running"):
            with self.subTest(labels=labels), self.assertRaises(ValueError):
                mood.evaluate(self.split, {"version": 6, "predictions": {"a": labels}}, {})
        for ratings in ({"t": votes()}, {"a": votes(1)}, {"a": {"calm": False}}):
            with self.subTest(ratings=ratings), self.assertRaises(ValueError):
                mood.evaluate(self.split, self.model, ratings)
        with self.assertRaises(ValueError):
            mood.evaluate(self.split, {"version": 6, "predictions": {"t": []}}, {})
        with self.assertRaises(ValueError):
            mood.evaluate(self.split, {**self.model, "version": True}, {})
        with self.assertRaises(ValueError):
            json.loads('{"a":{"calm":true,"calm":false}}', object_pairs_hook=mood._unique)

    def test_compare_on_identical_reviewed_tracks_only(self):
        older = {
            "version": 5,
            "predictions": {"a": [], "b": ["calm"], "c": ["calm"], "d": [], "f": []},
        }
        candidate = {
            "version": 6,
            "predictions": {"a": ["calm", "energy"], "b": ["energy"], "c": [], "d": [], "e": []},
        }
        result = mood.compare(self.split, candidate, self.ratings, older)
        self.assertEqual(result["common_analysis"], 4)
        self.assertEqual(result["lost_analysis"], ["f"])
        self.assertEqual(result["gained_analysis"], ["e"])
        self.assertEqual(result["baseline"]["categories"]["calm"]["fn"], 3)
        calm = result["paired"]["calm"]
        self.assertEqual(calm["paired_tracks"], 4)
        self.assertEqual(calm["baseline"]["fn"], 2)
        self.assertEqual(calm["fixed_false_negative_ids"], ["a"])
        self.assertEqual(calm["fixed_false_positive_ids"], ["b"])
        self.assertEqual(calm["new_false_negative_ids"], ["c"])
        self.assertEqual(calm["current"]["precision"], 1)
        self.assertEqual(calm["current"]["recall"], 1 / 3)
        energy = result["paired"]["energy"]
        self.assertEqual(energy["paired_tracks"], 2)
        self.assertEqual(energy["new_false_positive_ids"], ["a"])
        self.assertEqual(energy["fixed_false_negative_ids"], ["b"])
        self.assertIsNone(result["paired"]["running"]["current"]["precision"])

    def test_missing_analysis_or_unknown_rating_cannot_fix_an_error(self):
        old = {"version": 5, "predictions": {"a": ["energy"], "c": [], "e": ["calm"]}}
        new = {"version": 6, "predictions": {"d": ["calm"], "e": []}}
        result = mood.compare(self.split, new, self.ratings, old)
        self.assertEqual(result["lost_analysis"], ["a", "c"])
        for row in result["paired"].values():
            self.assertEqual(row["paired_tracks"], 0)
            self.assertIsNone(row["current"]["coverage"])
            self.assertIsNone(row["baseline"]["recall"])
            self.assertEqual(row["fixed_false_negative_ids"], [])
            self.assertEqual(row["fixed_false_positive_ids"], [])
        with self.assertRaises(ValueError):
            mood.compare(self.split, new, self.ratings, new)
        with self.assertRaises(ValueError):
            mood.compare(self.split, new, self.ratings, {"version": 5, "predictions": {"t": []}})

    def test_independent_category_scores_at_target_sample_sizes(self):
        for size in (300, 500):
            with self.subTest(size=size):
                ids = [f"r{i}" for i in range(size)]
                split = {**self.split, "control": [item(k, f"p{i}") for i, k in enumerate(ids)]}
                model = {"version": 6, "predictions": {k: ["calm", "energy"] for k in ids}}
                ratings = {k: votes(i % 5 != 0, i % 2 == 0) for i, k in enumerate(ids)}
                report = mood.evaluate(split, model, ratings)
                self.assertEqual(report["control_tracks"], size)
                self.assertEqual(report["target_coverage"], 1)
                self.assertEqual(report["categories"]["calm"]["precision"], 0.8)
                self.assertEqual(report["categories"]["energy"]["precision"], 0.5)
                self.assertIsNone(report["categories"]["running"]["precision"])
