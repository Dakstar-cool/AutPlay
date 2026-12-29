"""Generate two deterministic T01 test signals and measure a separately recorded WAV."""

import argparse
import json
import math
import struct
import wave
from pathlib import Path
from typing import BinaryIO

RATE = 48_000
BLOCK = RATE // 100
TONES = {
    "start": (900, 1400),
    "middle": (700, 1200),
    "seek": (1100, 1700),
    "switch": (600, 1900),
}


def block(name: str) -> bytes:
    # All tones have whole periods in 10 ms. Repetition adds no boundary clicks.
    return struct.pack(
        f"<{BLOCK}h",
        *(
            round(2400 * sum(math.sin(math.tau * f * i / RATE) for f in TONES[name]))
            for i in range(BLOCK)
        ),
    )


def generate(output: BinaryIO, track: str) -> None:
    parts = (("start", 5), ("middle", 75), ("seek", 40)) if track == "A" else (("switch", 120),)
    with wave.open(output, "wb") as wav:
        wav.setparams((1, 2, RATE, 0, "NONE", "NONE"))
        for name, duration in parts:
            second = block(name) * 100
            for _ in range(duration):
                wav.writeframesraw(second)


def matches(samples: tuple[int, ...], target: str) -> bool:
    energy = sum(x * x for x in samples)
    if energy < BLOCK * 32**2:
        return False
    for frequency in TONES[target]:
        # Goertzel power of one bin relative to the energy of the whole block.
        coefficient = 2 * math.cos(math.tau * frequency / RATE)
        a = b = 0.0
        for x in samples:
            a, b = x + coefficient * a - b, a
        if 2 * (a * a + b * b - coefficient * a * b) < 0.12 * BLOCK * energy:
            return False
    return True


def detect(source: BinaryIO, target: str, command_frame: int) -> int | str:
    """Anchor on the command in the recorder's own sample clock. Never infer it from the audio."""
    with wave.open(source, "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate()) != (1, 2, RATE):
            raise ValueError("Expected mono PCM16 at 48000 Hz")
        if not 30 * BLOCK <= command_frame < wav.getnframes():
            raise ValueError("Need at least 300 ms of pre-command audio and a valid command frame")
        wav.setpos(command_frame - 30 * BLOCK)
        run = 0
        for index in range(-30, 1500):
            data = wav.readframes(BLOCK)
            if len(data) != BLOCK * 2:
                raise ValueError("Incomplete observation before the 15 s deadline")
            samples = struct.unpack(f"<{BLOCK}h", data)
            if max(samples) == 32767 or min(samples) == -32768:
                raise ValueError("Clipped capture")
            present = matches(samples, target)
            if index < 0 and present:
                raise ValueError("Target tones already present before command")
            run = run + 1 if present else 0
            if run == 6:
                if index == 5:
                    raise ValueError("Onset inside the command block cannot be resolved")
                return (index - 5) * 10
    return "silent"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    create = commands.add_parser("generate")
    create.add_argument("track", choices=("A", "B"))
    create.add_argument("path", type=Path)
    read = commands.add_parser("detect")
    read.add_argument("path", type=Path)
    read.add_argument("target", choices=("start", "seek", "switch"))
    read.add_argument("command_frame", type=int)
    args = parser.parse_args()
    try:
        if args.action == "generate":
            with args.path.open("xb") as output:
                generate(output, args.track)
        else:
            with args.path.open("rb") as source:
                value = detect(source, args.target, args.command_frame)
            print(json.dumps({"target": args.target, "onset_ms": value, "block_ms": 10}))
    except (OSError, EOFError, ValueError, wave.Error) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
