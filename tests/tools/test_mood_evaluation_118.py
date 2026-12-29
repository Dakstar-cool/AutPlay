"""Synthetic, independent controls. No model, personal data or database is required."""

import hashlib
import json
import unittest
from itertools import combinations
from typing import Any
from unittest.mock import patch

from scripts import mood_evaluation_118 as evaluation
from scripts import mood_evaluation_1110 as moods

type Json = dict[str, Any]


def encode(value: object) -> bytes:
    return json.dumps(value, ensure_ascii=False).encode()


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def track(n: int) -> Json:
    return dict(
        track_id=f"opaque-{n}",
        recording_id=f"r-{n}",
        variant_id=f"v-{n}",
        sha256=sha(f"file-{n}".encode()),
        pcm_sha256=sha(f"pcm-{n}".encode()),
        service_ids=[f"source:{n}"],
        isrc=f"USAAA{n:07d}",
        artist_ids=[f"a-{n}", f"guest-{n}"],
        listener_ids=[f"private-{n}"],
        rights_verified=True,
    )


def inputs(count: int = 80) -> tuple[Json, Json, Json, Json]:
    split = dict(
        train=[track(1001)],
        validation=[track(1002)],
        control=[track(i) for i in range(count)],
        catalog_sha256=sha(evaluation.LABELS.read_bytes()),
        min_support=4,
        sampling="random",
    )
    stamp = sha(encode(split))
    baseline: Json = dict(version=5, mode="audio", split_sha256=stamp, predictions={})
    candidate: Json = dict(version=6, mode="audio", split_sha256=stamp, predictions={})
    ratings: Json = dict(split_sha256=stamp, blind=True, ratings={})
    for i in range(count):
        key = f"opaque-{i}"
        # Truth, before, after. One row per recording, no reconstruction from individual tags.
        truth, before, after = ("111", "110", "101", "010", "001", "010", "101", "000")[i % 8]
        ratings["ratings"][key] = dict(
            listener_ids=[f"private-{i}"],
            tags={"calm": truth == "1", "sound_electronic": None},
            waves={"calm": truth == "0"},
        )
        for doc, hit in ((baseline, before), (candidate, after)):
            doc["predictions"][key] = dict(
                tags=["calm"] if hit == "1" else [], waves=["calm"] if i % 2 else []
            )
    return split, candidate, ratings, baseline


def compare(documents: tuple[Json, Json, Json, Json], seed: int = 118) -> Json:
    split, current, votes, prior = documents
    return evaluation.compare(
        encode(split), encode(current), encode(votes), encode(prior), seed=seed, resamples=200
    )


def complete_inputs(count: int) -> tuple[Json, Json, Json, Json]:
    split, current, votes, prior = inputs(count)
    header, *body = evaluation.LABELS.read_text("utf-8").splitlines()
    catalog = {"tags": header.split("\t")[1:], "waves": [line.split("\t")[0] for line in body]}
    for key, row in votes["ratings"].items():
        truth = row["tags"]["calm"]
        for kind, names in catalog.items():
            row[kind] = dict.fromkeys(names, truth)
            for model in (prior, current):
                prediction = model["predictions"][key]
                prediction[kind] = names if prediction["tags"] else []
    return split, current, votes, prior


def mood_inputs(count: int = 8) -> tuple[Json, Json, Json]:
    split, current, votes, _ = inputs(count)
    split["min_support"] = 2
    pattern: tuple[tuple[list[str] | None, int | None, int], ...] = (
        (["sad", "happy"], 3, 0),
        (["sad"], 1, 3),
        (["happy"], 2, 3),
        ([], 0, 2),
        (None, 3, 0),
        (["sad", "happy"], None, 2),
        (["sad"], 3, 0),
        (["calm"], 0, 0),
    )
    for i, row in enumerate(split["control"]):
        labels, sad, happy = pattern[i % len(pattern)]
        key = row["track_id"]
        row["listener_ids"] = [f"private-{i}-{n}" for n in range(3)]
        current["predictions"][key] = dict(tags=labels, waves=["sad", "happy"])
        votes["ratings"][key] = {
            mood: {
                listener: None if yes is None else n < yes
                for n, listener in enumerate(row["listener_ids"])
            }
            for mood, yes in (("sad", sad), ("happy", happy))
        }
    votes["split_sha256"] = current["split_sha256"] = sha(encode(split))
    return split, current, votes


class Mood1110(unittest.TestCase):
    def test_blind_majority_and_unanimity_are_distinct_from_waves_and_coverage(self) -> None:
        docs = tuple(map(encode, mood_inputs(400)))
        report: Json = moods.evaluate(*docs)
        self.assertEqual(report, moods.evaluate(*docs))
        self.assertFalse(report["release_approval"])
        self.assertEqual(report["control_artists"], 800)
        self.assertEqual(report["artist_groups"], 400)
        self.assertEqual(report["missing_analysis"], 50)
        self.assertEqual(report["empty_predictions"], 50)
        for prefix in ("opaque-", "private-", "guest-", "source:"):
            self.assertNotIn(prefix, json.dumps(report))
        sad = report["categories"]["sad"]
        happy = report["categories"]["happy"]
        self.assertEqual((sad["coverage"], happy["coverage"]), (0.5, 3 / 8))
        self.assertEqual((sad["incomplete_reviews"], happy["incomplete_reviews"]), (50, 0))
        self.assertEqual((sad["disputed"], happy["disputed"]), (100, 100))
        self.assertEqual(sad["majority"]["assigned_without_review"], 50)
        self.assertEqual(sad["majority"]["positive_without_analysis"], 50)
        for stats, positive, wrong, missed in (
            (sad["majority"], 100, 50, 50),
            (happy["majority"], 100, 50, 100),
            (sad["unanimous"], 100, 0, 0),
            (happy["unanimous"], 50, 50, 50),
        ):
            self.assertEqual((stats["tp"], stats["fp"], stats["fn"]), (positive, wrong, missed))
            self.assertEqual(stats["precision"], positive / (positive + wrong))
            self.assertEqual(stats["recall"], positive / (positive + missed))
            self.assertEqual(stats["insufficient"], [])

    def test_sparse_answers_and_lost_analysis_are_not_negative_votes(self) -> None:
        split, current, votes = mood_inputs()
        for row in votes["ratings"].values():
            row["sad"].popitem()
        del votes["ratings"]["opaque-1"]
        del current["predictions"]["opaque-2"]
        report: Json = moods.evaluate(encode(split), encode(current), encode(votes))
        sad, happy = (report["categories"][label] for label in moods.MOODS)
        self.assertEqual(sad["incomplete_reviews"], 8)
        self.assertIsNone(sad["majority"]["precision"])
        self.assertIsNone(sad["unanimous"]["recall"])
        self.assertEqual(sad["majority"]["assigned_without_review"], 4)
        self.assertEqual(happy["incomplete_reviews"], 1)
        self.assertEqual(happy["coverage"], 2 / 8)
        self.assertEqual(happy["majority"]["positive_without_analysis"], 1)

    def test_guest_connections_bound_support_even_through_missing_analysis(self) -> None:
        split, current, votes = mood_inputs()
        rows = split["control"]
        for src, dst in ((0, 4), (4, 1), (1, 6)):
            rows[dst]["artist_ids"].append(rows[src]["artist_ids"][1])
        votes["split_sha256"] = current["split_sha256"] = sha(encode(split))
        report: Json = moods.evaluate(encode(split), encode(current), encode(votes))
        self.assertEqual((report["artist_groups"], report["largest_group_tracks"]), (5, 4))
        sad = report["categories"]["sad"]["majority"]
        self.assertEqual(sad["artist_groups"]["assignments"], 1)
        self.assertEqual(sad["insufficient"], ["assignments"])

    def test_unblinded_unregistered_or_mixed_inputs_are_rejected_without_ids(self) -> None:
        for n in range(9):
            split, current, votes = mood_inputs()
            row = votes["ratings"]["opaque-0"]["happy"]
            match n:
                case 0:
                    votes["blind"] = False
                case 1:
                    row["private-other"] = True
                case 2:
                    row["private-0-0"] = 1
                case 3:
                    votes["ratings"]["opaque-1001"] = votes["ratings"]["opaque-0"]
                case 4:
                    split["control"][0]["artist_ids"].append("guest-1001")
                case 5:
                    split["control"][0]["listener_ids"].append("private-1002")
                case 6:
                    split["control"][0]["listener_ids"].append("private-extra")
                case 7:
                    votes["split_sha256"] = "0" * 64
                case 8:
                    current["split_sha256"] = "0" * 64
            if n in (4, 5, 6):
                votes["split_sha256"] = current["split_sha256"] = sha(encode(split))
            with self.subTest(n=n), self.assertRaises(ValueError) as err:
                moods.evaluate(encode(split), encode(current), encode(votes))
            for prefix in ("opaque-", "private-", "guest-"):
                self.assertNotIn(prefix, str(err.exception))


class Compare118(unittest.TestCase):
    def test_entire_vocabulary_is_scored_in_both_channels(self) -> None:
        report = compare(complete_inputs(40))
        for kind, size in (("tags", 34), ("waves", 99)):
            self.assertEqual(len(report[kind]["categories"]), size)
            self.assertEqual(report[kind]["insufficient_labels"], 0)
            for stats in report[kind]["categories"].values():
                self.assertEqual(stats["paired"]["tracks"], 40)
                self.assertEqual(stats["paired"]["baseline"]["coverage"], 0.5)
                self.assertEqual(stats["paired"]["difference"]["f1"], 0.25)
                self.assertEqual(stats["current"]["tp"], 15)

    def test_sparse_bootstrap_exposes_undefined_denominators(self) -> None:
        split, current, votes, prior = inputs()
        split["min_support"] = 2
        for doc in (current, votes, prior):
            doc["split_sha256"] = sha(encode(split))
        for index, row in enumerate(votes["ratings"].values()):
            row["tags"]["calm"] = index < 2
        result = compare((split, current, votes, prior))["tags"]["categories"]["calm"]
        self.assertIn("unstable_denominator", result["paired"]["insufficient"])
        self.assertEqual(result["status"], "INSUFFICIENT_DATA")
        self.assertGreater(result["current"]["undefined_resamples"]["recall"], 10)
        self.assertIsNone(result["current"]["ci95"]["recall"])
        self.assertIsNotNone(result["current"]["ci95"]["tp"])

    def test_equal_totals_do_not_hide_disjoint_false_positives(self) -> None:
        docs = inputs(80)
        _, current, ratings, prior = docs
        # Both find the same 40 positives. Each assigns a different 20 negatives.
        for i, (key, row) in enumerate(ratings["ratings"].items()):
            for kind in ("tags", "waves"):
                row[kind] = {"calm": i < 40}
                prior["predictions"][key][kind] = ["calm"] if i < 60 else []
                current["predictions"][key][kind] = ["calm"] if i < 40 or i >= 60 else []
        report = compare(docs)
        for kind in ("tags", "waves"):
            pair = report[kind]["categories"]["calm"]["paired"]
            self.assertEqual((pair["fixed_fp"], pair["new_fp"]), (20, 20))
            delta = pair["difference"]
            for metric in evaluation.METRICS:
                self.assertEqual(delta[metric], 0)
            for metric in ("tp", "fn", "recall"):
                self.assertEqual(delta["ci95"][metric], [0, 0])
            # The TP count varies, but it varies identically in each paired draw.
            low, high = pair["baseline"]["ci95"]["tp"]
            self.assertLess(low, 40)
            self.assertGreater(high, 40)
            for metric in ("fp", "precision", "f1"):
                low, high = delta["ci95"][metric]
                self.assertLess(low, 0)
                self.assertGreater(high, 0)

    def test_outer_percentiles_use_the_sorted_paired_differences(self) -> None:
        # Fix only the draws. In each, 20 negatives and one positive are assigned by
        # both versions. The other 99 positives go to just one version, giving a TP
        # difference of 2*i - 99. The outer bounds of 100 draws use i = 2 and 97.
        draws = [(0, 0, 0, 20, 0, i, 99 - i, 1) for i in range(100)]
        with patch.object(evaluation, "_resample", side_effect=draws[::2] + draws[1::2]):
            _, _, pair = evaluation._summaries(draws[49], minimum=4, seed=118, repeats=100)
        delta: Json = pair["difference"]
        self.assertEqual(delta["resampled"], 100)
        self.assertEqual(delta["tp"], -1)
        self.assertEqual(delta["ci95"]["tp"], [-95, 95])
        self.assertEqual(delta["ci95"]["fn"], [-95, 95])
        self.assertEqual(delta["ci95"]["fp"], [0, 0])
        self.assertEqual(delta["ci95"]["precision"], [3 / 23 - 98 / 118, 98 / 118 - 3 / 23])

    def test_undefined_paired_precision_counts_the_union_of_missing_denominators(self) -> None:
        # Four negatives and eight positives. Assignments split evenly between versions.
        full = (4, 0, 0, 0, 0, 4, 4, 0)
        no_old = (4, 0, 0, 0, 0, 8, 0, 0)
        no_new = (4, 0, 0, 0, 0, 0, 8, 0)
        neither = (12, 0, 0, 0, 0, 0, 0, 0)
        for valid in (95, 94):
            draws = [full] * valid + [neither, no_old, no_old] + [no_new] * (97 - valid)
            with (
                self.subTest(valid=valid),
                patch.object(evaluation, "_resample", side_effect=draws),
            ):
                old, new, pair = evaluation._summaries(full, minimum=4, seed=118, repeats=100)
                delta: Json = pair["difference"]
                for stats, missing in ((old, 3), (new, 98 - valid), (delta, 100 - valid)):
                    self.assertEqual(
                        stats["undefined_resamples"],
                        dict(tp=0, fp=0, fn=0, precision=missing, recall=1, f1=1),
                    )
                for version in (old, new):
                    intervals = version["ci95"]
                    assert isinstance(intervals, dict)
                    self.assertEqual(intervals["precision"], [1, 1])
                self.assertEqual(delta["ci95"]["precision"], [0, 0] if valid == 95 else None)
                self.assertEqual(
                    pair["insufficient"], [] if valid == 95 else ["unstable_denominator"]
                )

    def test_minimum_support_is_checked_on_the_paired_intersection(self) -> None:
        docs = inputs(8)
        # Exactly four positives, negatives and assignments per version.
        raw = tuple(encode(doc) for doc in docs)
        with self.assertRaisesRegex(ValueError, "at least 100"):
            evaluation.compare(*raw, resamples=99)
        report: Json = evaluation.compare(*raw, resamples=100)
        pair = report["tags"]["categories"]["calm"]["paired"]
        self.assertEqual(pair["difference"]["resampled"], 100)
        # A missing analysis for a true negative removes only that observation.
        docs[1]["predictions"]["opaque-7"]["tags"] = None
        row = compare(docs)["tags"]["categories"]["calm"]
        self.assertEqual(row["baseline"]["resampled"], 200)
        self.assertEqual(row["paired"]["negative"], 3)
        self.assertEqual(row["paired"]["insufficient"], ["too_few_negative"])
        self.assertEqual(row["paired"]["difference"]["resampled"], 0)
        self.assertIsNone(row["paired"]["difference"]["ci95"]["fp"])

    def test_exact_metrics_and_direction_of_paired_changes(self) -> None:
        docs = inputs()
        report = compare(docs)
        self.assertEqual(compare(docs), report)
        self.assertFalse(report["release_approval"])
        self.assertNotIn("opaque-", json.dumps(report))
        self.assertNotIn("private-", json.dumps(report))
        tags = report["tags"]["categories"]
        waves = report["waves"]["categories"]
        self.assertEqual((len(tags), len(waves)), (34, 99))
        self.assertIn("aggressive+running+genre:rock", waves)
        self.assertIn("g.electronic", waves)
        self.assertEqual(report["tags"]["insufficient_labels"], 33)
        self.assertEqual(report["waves"]["insufficient_labels"], 98)
        pair = tags["calm"]["paired"]
        self.assertEqual(tags["calm"]["status"], "ESTIMATED")
        self.assertEqual(pair["tracks"], 80)
        for name, expected in (
            ("baseline", [20, 20, 20, 0.5, 0.5, 0.5]),
            ("current", [30, 10, 10, 0.75, 0.75, 0.75]),
            ("difference", [10, -10, -10, 0.25, 0.25, 0.25]),
        ):
            self.assertEqual([pair[name][k] for k in evaluation.METRICS], expected)
            for key, point in zip(evaluation.METRICS, expected, strict=True):
                low, high = pair[name]["ci95"][key]
                self.assertLessEqual(low, point)
                self.assertGreaterEqual(high, point)
        self.assertEqual(
            [pair[k] for k in ("fixed_fp", "new_fp", "fixed_fn", "new_fn")], [20, 10, 20, 10]
        )
        # Pairing makes every bootstrap delta zero for identical decisions on nontrivial data.
        for label in evaluation.METRICS:
            self.assertEqual(waves["calm"]["paired"]["difference"]["ci95"][label], [0, 0])
        self.assertEqual(tags["sound_electronic"]["uncertain"], 80)
        self.assertEqual(tags["electronic"]["unrated"], 80)
        self.assertEqual(waves["g.electronic"]["paired"]["tracks"], 0)
        self.assertIsNone(waves["g.electronic"]["current"]["precision"])

    def test_missing_analysis_cannot_fix_an_error_or_create_a_pair(self) -> None:
        docs = inputs(8)
        _, current, ratings, old = docs
        current["predictions"]["opaque-3"]["tags"] = None
        del current["predictions"]["opaque-2"]
        del old["predictions"]["opaque-4"]
        ratings["ratings"]["opaque-0"]["tags"]["calm"] = None
        del ratings["ratings"]["opaque-1"]
        report = compare(docs)
        tags = report["tags"]
        self.assertEqual((tags["lost_analysis"], tags["gained_analysis"]), (2, 1))
        self.assertEqual(report["waves"]["lost_analysis"], 1)
        self.assertEqual(tags["current"]["analysis_coverage"], 6 / 8)
        self.assertEqual(tags["current"]["empty_predictions"], 3)
        row = tags["categories"]["calm"]
        self.assertEqual([row[k] for k in ("reviewed", "uncertain", "unrated")], [6, 1, 1])
        self.assertEqual(row["current"]["positive_without_analysis"], 1)
        self.assertEqual(row["current"]["assigned_without_review"], 1)
        self.assertEqual(row["paired"]["tracks"], 3)
        self.assertEqual(row["paired"]["fixed_fp"], 1)
        self.assertEqual(row["paired"]["fixed_fn"], 1)
        self.assertEqual(row["status"], "INSUFFICIENT_DATA")
        self.assertIn("too_few_positive", row["paired"]["insufficient"])
        self.assertIsNone(row["paired"]["difference"]["ci95"]["f1"])

    def test_minimum_and_denominators_are_explicit(self) -> None:
        docs = inputs()
        for row in docs[1]["predictions"].values():
            row["tags"] = []
        mood = compare(docs)["tags"]["categories"]["calm"]
        self.assertEqual(mood["status"], "INSUFFICIENT_DATA")
        self.assertIn("too_few_current_assignments", mood["paired"]["insufficient"])
        self.assertEqual(mood["current"]["recall"], 0)
        self.assertEqual(mood["current"]["f1"], 0)
        self.assertIsNone(mood["current"]["precision"])
        self.assertIsNone(mood["paired"]["difference"]["precision"])
        docs[2]["ratings"].clear()
        row = compare(docs)["tags"]["categories"]["calm"]
        self.assertIsNone(row["current"]["f1"])
        self.assertIsNone(row["current"]["recall"])
        self.assertEqual(row["unrated"], 80)

    def test_three_way_separation_and_guest_credits(self) -> None:
        for a, b in combinations(evaluation.SPLITS, 2):
            for field in (
                "track_id",
                "recording_id",
                "variant_id",
                "sha256",
                "pcm_sha256",
                "service_ids",
                "isrc",
                "artist_ids",
                "listener_ids",
            ):
                with self.subTest(a=a, b=b, field=field):
                    docs = inputs(2)
                    source = docs[0][a][0]
                    target = docs[0][b][0]
                    if field in ("artist_ids", "service_ids", "listener_ids"):
                        target[field].append(source[field][-1])
                    else:
                        target[field] = source[field]
                    with self.assertRaisesRegex(ValueError, "overlap or duplicate: " + field):
                        compare(docs)

    def test_no_repeated_segment_can_inflate_support(self) -> None:
        docs = inputs(2)
        docs[0]["control"][1]["recording_id"] = "r-0"
        with self.assertRaisesRegex(ValueError, "recording_id"):
            compare(docs)

    def test_manifest_required_and_frozen_before_both_versions(self) -> None:
        for field, value in (
            ("artist_ids", []),
            ("artist_ids", ["a", "a"]),
            ("isrc", "US123"),
            ("pcm_sha256", "short"),
            ("rights_verified", 1),
            ("service_ids", ["123"]),
        ):
            docs = inputs(2)
            docs[0]["control"][0][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError) as error:
                compare(docs)
            self.assertNotIn("split mismatch", str(error.exception))
        for index in (1, 2, 3):
            docs = inputs(2)
            docs[index]["split_sha256"] = "0" * 64
            with self.subTest(index=index), self.assertRaises(ValueError):
                compare(docs)
        for field, value in (
            ("validation", []),
            ("sampling", "active"),
            ("catalog_sha256", "0" * 64),
            ("min_support", True),
        ):
            docs = inputs(2)
            docs[0][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError) as error:
                compare(docs)
            self.assertNotIn("split mismatch", str(error.exception))

    def test_ambiguous_documents_and_nonblind_ratings_are_rejected(self) -> None:
        for index in range(10):
            docs = inputs(2)
            _, candidate, ratings, prior = docs
            values = candidate["predictions"]["opaque-0"]
            vote = ratings["ratings"]["opaque-0"]
            match index:
                case 0:
                    ratings["blind"] = False
                case 1:
                    vote["listener_ids"] = ["unknown"]
                case 2:
                    vote["tags"]["calm"] = 1
                case 3:
                    values["tags"] = ["calm", "calm"]
                case 4:
                    values["tags"] = ["g.electronic"]
                case 5:
                    values["waves"] = ["sound_electronic"]
                case 6:
                    candidate["version"] = prior["version"]
                case 7:
                    prior["mode"] = "audio_catalog"
                case 8:
                    candidate["predictions"]["opaque-1001"] = values
                case 9:
                    vote["waves"]["unknown"] = True
            with self.subTest(index=index), self.assertRaises(ValueError):
                compare(docs)
        for invalid in (b'{"track":1,"track":2}', b'{"value":NaN}', b'{"value":Infinity}'):
            with self.assertRaises(ValueError):
                evaluation.compare(invalid, b"{}", b"{}", b"{}")
