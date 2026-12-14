"""Сверка пропусков одного обезличенного профиля после объединения ID в Room.

Принимаются только завершённые события из разрешённой выборки. Отчёт скрывает
ID сеансов и событий. Источники и версии берутся из двух снимков самого события.
"""

import argparse
import json
from collections import defaultdict
from pathlib import Path

IDS = ("event_id", "track_id", "activity", "session_id", "reason")
FIELDS = {*IDS, "played_ms", "duration_ms", "excluded", "selection", "start"}
SHAPE = ("revision", "source", "version")
REASONS = {"MANUAL_NEXT", "AUTO", "EXIT", "SLEEP_TIMER", "ERROR"}
CATALOG = (
    Path(__file__).resolve().parents[1]
    / "server/src/autplay/domain/labels/autplay-wave-activities.tsv"
)
ACTIVITIES = {line.split("\t")[0] for line in CATALOG.read_text("utf-8").splitlines()[1:]}


def _int(n, minimum):
    return type(n) is int and n >= minimum


def _validate(event):
    if not isinstance(event, dict) or set(event) != FIELDS:
        raise ValueError("Неверный набор полей события")
    if any(
        not isinstance(v, str) or not v or v != v.strip() or not v.isprintable()
        for v in (event[k] for k in IDS)
    ):
        raise ValueError("Нужны непустые идентификаторы и причина завершения")
    if event["activity"] not in ACTIVITIES or event["reason"] not in REASONS:
        raise ValueError("Неизвестная категория волны или причина завершения")
    if type(event["excluded"]) is not bool or not _int(event["played_ms"], 0):
        raise ValueError("Проверьте excluded и played_ms")
    if event["duration_ms"] is not None and not _int(event["duration_ms"], 1):
        raise ValueError("Неверная длительность")
    for snapshot in (event["selection"], event["start"]):
        if snapshot is None:
            continue
        if not isinstance(snapshot, dict) or set(snapshot) != set(SHAPE):
            raise ValueError("Неверный набор полей снимка")
        source, version = snapshot["source"], snapshot["version"]
        if (
            not _int(snapshot["revision"], 0)
            or snapshot["revision"] >= 2**53
            or source
            not in (
                "inferred",
                "file",
                "explicit",
                "absent",
                "unknown",
            )
        ):
            raise ValueError("Неверная ревизия или источник")
        if version is not None and (source != "inferred" or not _int(version, 1)):
            raise ValueError("Неверная версия оценки")


def _attribution(a, b):
    if a is None or b is None:
        return None, None, ("missing_snapshot",)
    issues = tuple(k + "_changed" for k in SHAPE if a[k] != b[k])
    source = a["source"] if a["source"] == b["source"] else None
    if not issues and source == "inferred" and a["version"] is None:
        issues = ("unknown_version",)
    return source, None if issues else a["version"], issues


def _counts(events):
    valid = [e for e in events if e["reason"] != "ERROR"]
    starts = [e for e in valid if e["played_ms"] > 0]
    manual = [e for e in starts if e["reason"] == "MANUAL_NEXT"]

    def long_play(e):
        return e["duration_ms"] is not None and 10 * e["played_ms"] >= 7 * e["duration_ms"]

    def sessions(rows):
        return len({e["session_id"] for e in rows})

    # ActivityListening.penalty без временного затухания. Нулевые переходы вне знаменателя.
    penalized = [
        e
        for e in manual
        if not long_play(e) and (e["played_ms"] < 10_000 or e["duration_ms"] is not None)
    ]
    late = sum(map(long_play, manual))
    penalized_sessions = sessions(penalized)
    return {
        "errors": len(events) - len(valid),
        "starts": len(starts),
        "played_ms": sum(e["played_ms"] for e in starts),
        "zero_ms": len(valid) - len(starts),
        "manual_zero_ms": sum(e["reason"] == "MANUAL_NEXT" and not e["played_ms"] for e in valid),
        "manual": len(manual),
        "manual_played_ms": sorted(e["played_ms"] for e in manual),
        "manual_per_start": len(manual) / len(starts) if starts else None,
        "penalized": len(penalized),
        "late": late,
        "unscored_manual": len(manual) - late - len(penalized),
        "sessions": sessions(starts),
        "manual_sessions": sessions(manual),
        "penalized_sessions": penalized_sessions,
        "long_auto": sum(e["reason"] == "AUTO" and long_play(e) for e in starts),
    }


def review(document):
    if not isinstance(document, dict) or set(document) != {"events"}:
        raise ValueError("Ожидается объект, содержащий только поле events")
    events = document["events"]
    if not isinstance(events, list):
        raise ValueError("Ожидается список событий")
    for event in events:
        _validate(event)
    private = {e["event_id"] for e in events if e["excluded"]}
    seen, groups, contrasts = {}, defaultdict(list), defaultdict(list)
    waves, models = defaultdict(list), defaultdict(list)
    session_activities = {}
    replays = 0
    for event in events:
        identity = event["event_id"]
        if identity in private:
            continue
        if identity in seen:
            if event != seen[identity]:
                raise ValueError("Содержимое повторного события отличается")
            replays += 1
            continue
        seen[identity] = event
        activity = event["activity"]
        if session_activities.setdefault(event["session_id"], activity) != activity:
            raise ValueError("Один сеанс не может относиться к разным волнам")
        source, version, issues = _attribution(event["selection"], event["start"])
        groups[event["track_id"], activity, source, version, issues].append(event)
        waves[activity].append(event)
        if version is not None:
            models[activity, version].append(event)
    rows = []
    for key in sorted(groups, key=repr):
        track, activity, source, version, issues = key
        counts = _counts(groups[key])
        rows.append(
            {
                "track_id": track,
                "activity": activity,
                "source": source,
                "version": version,
                "issues": list(issues),
                "repeated_penalized": counts["penalized_sessions"] >= 2,
                **counts,
            }
        )
    for row in rows:
        if row["version"] is not None and row["long_auto"]:
            contrasts[row["track_id"], row["version"]].append(row["activity"])
    candidates = [
        {
            "track_id": row["track_id"],
            "activity": row["activity"],
            "other_activity": other,
            "version": row["version"],
        }
        for row in rows
        if row["version"] is not None and row["repeated_penalized"]
        for other in contrasts[row["track_id"], row["version"]]
        if other != row["activity"]
    ]
    return {
        "excluded_events": len(private),
        "replays": replays,
        "errors": sum(row["errors"] for row in rows),
        "activities": [{"activity": key, **_counts(waves[key])} for key in sorted(waves)],
        "models": [
            {"activity": key[0], "version": key[1], **_counts(models[key])}
            for key in sorted(models)
        ],
        "groups": rows,
        "review_candidates": candidates,
    }


def _unique(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Повтор ключа JSON")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    args = parser.parse_args()
    try:
        report = review(json.loads(args.input.read_text("utf-8-sig"), object_pairs_hook=_unique))
    except OSError:
        parser.error("Ошибка чтения файла")
    except ValueError as error:
        parser.error(str(error))
    print(json.dumps(report, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
