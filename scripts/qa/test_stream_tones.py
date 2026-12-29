"""Generated fixtures only. No audio devices or recordings."""

import io
import unittest
import wave
from tempfile import TemporaryFile

from scripts.qa.stream_tones import BLOCK, RATE, block, detect, generate


def capture(data: bytes) -> io.BytesIO:
    source = io.BytesIO()
    with wave.open(source, "wb") as wav:
        wav.setparams((1, 2, RATE, 0, "NONE", "NONE"))
        wav.writeframes(data)
    source.seek(0)
    return source


class StreamTonesTest(unittest.TestCase):
    def test_generated_tracks_match_the_requested_operation(self) -> None:
        for name, track, second in (("start", "A", 0), ("seek", "A", 96), ("switch", "B", 0)):
            with TemporaryFile() as output:
                generate(output, track)
                output.seek(0)
                with wave.open(output, "rb") as wav:
                    self.assertEqual(120 * RATE, wav.getnframes())
                    wav.setpos(second * RATE)
                    signal = wav.readframes(BLOCK * 6)
            data = block("middle") * 45 + signal
            self.assertEqual(150, detect(capture(data), name, 30 * BLOCK))

    def test_rejects_old_tones_clipping_and_incomplete_capture(self) -> None:
        for data in (
            block("start") * 50,
            block("middle") * 30 + block("start") * 6,
            b"\xff\x7f" * RATE,
            block("middle") * 60,
        ):
            with self.assertRaises(ValueError):
                detect(capture(data), "start", 30 * BLOCK)

    def test_brief_signal_is_not_a_success(self) -> None:
        quiet = bytes(BLOCK * 2)
        data = quiet * 30 + block("start") * 5 + quiet * 1495
        self.assertEqual("silent", detect(capture(data), "start", 30 * BLOCK))
