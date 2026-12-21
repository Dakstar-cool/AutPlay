"""IDs shared with Android. Search synonyms never become inferred track tags."""

from pathlib import Path
from uuid import UUID

_catalog = Path(__file__).with_name("labels") / "autplay-wave-activities.tsv"
WAVE_SOURCES = {
    fields[0]: fields[1]
    for fields in (line.split("\t") for line in _catalog.read_text("utf-8").splitlines()[1:])
}
# Queue identifiers, never inferred mood labels or search aliases.
WAVE_MIX_IDS = frozenset({"mix_groove_one", "mix_reading_one"})
WAVE_CONTEXT_IDS = frozenset(
    {
        "pop",
        "rock",
        "hip_hop",
        "electronic",
        "jazz",
        "classical",
        "genre_other",
        "album_wave",
        "work_mode",
        "sleep_mode",
    }
)
WAVE_HISTORY_IDS = frozenset(WAVE_SOURCES) | WAVE_MIX_IDS | WAVE_CONTEXT_IDS

# Keep the six previously supported child protocol values for compatibility.
# Only the analysis subset is produced by the current local signal classifier.
CHILD_MOOD_IDS = frozenset(
    key for key, source in WAVE_SOURCES.items() if source in {"analysis", "metadata"}
)


def validate_wave_activity(activity: object, origin: object, excluded: object) -> None:
    """Only wave listens eligible for personal ranking can carry this playback fact."""
    if (
        excluded is not False
        or origin not in ("WAVE", "RECOMMENDED")
        or not isinstance(activity, dict)
        or set(activity) != {"id", "session_id", "metadata_revision", "end_reason"}
        or not isinstance(activity["id"], str)
        or activity["id"] not in WAVE_HISTORY_IDS
        or activity["end_reason"] not in ("MANUAL_NEXT", "AUTO", "EXIT", "SLEEP_TIMER", "ERROR")
    ):
        raise ValueError("wave activity")
    session_id = activity["session_id"]
    if not isinstance(session_id, str) or str(UUID(session_id)) != session_id:
        raise ValueError("wave session")
    revision = activity["metadata_revision"]
    if revision is not None and (type(revision) is not int or not 0 <= revision <= 2**53 - 1):
        raise ValueError("wave metadata revision")
