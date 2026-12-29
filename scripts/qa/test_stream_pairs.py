"""Synthetic cases for the offline T01 report. These numbers are not measurements."""

import csv
import io
import json
import sys
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

from scripts.qa import stream_pairs as qa


def fixture(experiment: str = "cold", confirm: bool = False) -> list[dict[str, str]]:
    rows = qa.plan(experiment, confirm)
    for row in rows:
        row.update(dict.fromkeys(qa.SETUP, "fixture"))
        row.update(dict.fromkeys(qa.CHECKS, "yes"))
        row.update(dict.fromkeys(qa.TIMES, "400"))
        row.update(dict.fromkeys(qa.INCIDENTS, "0"))
        row.update(
            observed=row["planned"],
            source="acoustic",
            track="one",
            switch_to="two",
            seek_to_ms="50000",
            requests="5",
            bytes="250000",
        )
    return rows


class StreamPairsTest(unittest.TestCase):
    def test_isolated_modes_and_reverse_order(self) -> None:
        for experiment, modes in qa.MODES.items():
            rows = fixture(experiment, confirm=True)
            self.assertEqual("ABBAABBAABBA", "".join(r["arm"] for r in rows))
            summary = qa.report(rows)
            self.assertEqual({"A": modes[0], "B": modes[1]}, summary["modes"])
            self.assertEqual(6, summary["paired"]["first_ms"]["pairs"])
        self.assertEqual(("fixed48", "48to192"), qa.MODES["range"])
        self.assertEqual(("standard", "48to192"), qa.MODES["range_base"])

    def test_reverse_block_can_contradict_the_first(self) -> None:
        rows = fixture(confirm=True)
        for row in rows:
            row["first_ms"] = "1500"
            if row["arm"] == "B":
                row["first_ms"] = "1300" if int(row["pair"]) <= 3 else "1501"
        initial, reverse = qa.report(rows)["by_block"]
        self.assertEqual(3, initial["paired"]["first_ms"]["B_lower"])
        self.assertEqual(3, reverse["paired"]["first_ms"]["B_higher"])
        self.assertEqual(0, reverse["all_attempts"]["A"]["first_over_target"])
        self.assertEqual(3, reverse["all_attempts"]["B"]["first_over_target"])

    def test_uses_the_median_of_paired_changes_and_keeps_recovered_406(self) -> None:
        rows = fixture()
        for row, value in zip(rows, (100, 200, 190, 200, 500, 300), strict=True):
            row["first_ms"] = str(value)
        rows[2].update(http406="1", other_errors="1")
        summary = qa.report(rows)
        first = summary["paired"]["first_ms"]
        self.assertEqual(-10, first["median_B_minus_A"])
        self.assertEqual(2, first["B_lower"])
        self.assertEqual(1, summary["all_attempts"]["B"]["http406"])
        self.assertEqual(1, summary["all_attempts"]["B"]["other_errors"])

    def test_missing_sound_and_timeout_never_count_as_zero_or_cheap_traffic(self) -> None:
        rows = fixture()
        rows[1].update(first_ms="silent", repeat_ms="skipped", cancel_ms="timeout", leaks="1")
        rows[2].update(outside_buffer="no")
        rows[5].update(first_ms="error")
        summary = qa.report(rows)
        self.assertEqual(1, summary["paired"]["first_ms"]["pairs"])
        self.assertEqual(2, summary["paired"]["seek_ms"]["pairs"])
        self.assertEqual({"pairs": 0}, summary["paired"]["bytes"])
        self.assertEqual(1, summary["all_attempts"]["B"]["leaks"])
        self.assertEqual(1, summary["all_attempts"]["B"]["failures"]["cancel_ms.timeout"])
        self.assertEqual(750000, summary["all_attempts"]["B"]["bytes"])

    def test_mismatch_excludes_the_whole_pair_without_hiding_incidents(self) -> None:
        for key in (*qa.SETUP, *qa.TARGET, *qa.CHECKS[:-1], "observed"):
            with self.subTest(key=key):
                rows = fixture("range")
                rows[2].update({key: "no" if key in qa.CHECKS else "123", "late_audio": "1"})
                summary = qa.report(rows)
                self.assertEqual({"2": [key]}, summary["excluded"])
                self.assertEqual(2, summary["paired"]["first_ms"]["pairs"])
                self.assertEqual(1, summary["all_attempts"]["B"]["late_audio"])

    def test_rejects_non_acoustic_or_corrupt_series(self) -> None:
        for field, value in (
            ("source", "advancing"),
            ("experiment", "range"),
            ("arm", "A"),
            ("pair", "4"),
            ("cancel_ms", "silent"),
            ("first_ms", "0"),
            ("bytes", "-1"),
            ("requests", ""),
        ):
            with self.subTest(field=field):
                rows = fixture()
                rows[1][field] = value
                with self.assertRaises(ValueError):
                    qa.report(rows)
        with self.assertRaises(ValueError):
            qa.report(fixture()[:-1])

    def test_cli_writes_new_plans_only_and_reads_completed_csv(self) -> None:
        with TemporaryDirectory() as folder:
            path = Path(folder) / "trial.csv"
            with patch.object(sys, "argv", ["cli", "plan", "cold", str(path)]):
                qa.main()
                with path.open(encoding="utf-8", newline="") as source:
                    self.assertEqual(qa.plan("cold", False), list(csv.DictReader(source)))
                with redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
                    qa.main()
            with path.open("w", encoding="utf-8-sig", newline="") as output:
                writer = csv.DictWriter(output, fieldnames=qa.FIELDS)
                writer.writeheader()
                writer.writerows(fixture())
            captured = io.StringIO()
            with patch.object(sys, "argv", ["cli", "report", str(path)]), redirect_stdout(captured):
                qa.main()
            self.assertEqual(3, json.loads(captured.getvalue())["paired"]["seek_ms"]["pairs"])


if __name__ == "__main__":
    unittest.main()
