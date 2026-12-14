"""Сверка предсказаний Sona по слепым оценкам слушателей."""

import argparse
import json
from pathlib import Path

TARGETS = ("calm", "energy", "running")
LABELS = {*TARGETS, "sleep", "evening", "focus"}


def _unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Повтор ключа JSON {key!r}")
        result[key] = value
    return result


def _fields(obj, keys):
    if not isinstance(obj, dict) or set(obj) != set(keys):
        raise ValueError("Проверьте набор полей " + ", ".join(keys))


def _identifier(value):
    return isinstance(value, str) and bool(value) and value.isprintable() and value == value.strip()


def _group(rows):
    if not isinstance(rows, list) or not rows:
        raise ValueError("Нужен непустой список записей")
    tracks = set()
    artists = set()
    for row in rows:
        _fields(row, ("track_id", "artist_ids"))
        track, credits = row["track_id"], row["artist_ids"]
        if not _identifier(track) or track in tracks:
            raise ValueError(f"Пустой, некорректный или повторный ID записи {track!r}")
        if not isinstance(credits, list) or not credits or not all(map(_identifier, credits)):
            raise ValueError(f"Для записи {track!r} не указан полный состав исполнителей")
        if len(credits) != len(set(credits)):
            raise ValueError(f"Для записи {track!r} повторён ID исполнителя")
        tracks.add(track)
        artists.update(credits)
    return tracks, artists


def _ratio(n, d):
    return n / d if d else None


def _metrics(label, tracks, predictions, ratings):
    assigned = {t for t, labels in predictions.items() if label in labels}
    reviewed = {t for t, votes in ratings.items() if votes[label] is not None}
    positive = {t for t in reviewed if ratings[t][label]}
    # Пустой список означает отказ от назначения. Пропущенный анализ сравнивать нельзя.
    comparable = reviewed & predictions.keys()
    tp = len(assigned & positive)
    fp = (assigned & reviewed) - positive
    fn = (positive & comparable) - assigned
    return {
        "assigned": len(assigned),
        "coverage": _ratio(len(assigned), len(tracks)),
        "reviewed": len(reviewed),
        "comparable": len(comparable),
        "assigned_without_review": len(assigned - reviewed),
        "positive_without_analysis": len(positive - comparable),
        "tp": tp,
        "fp": len(fp),
        "fn": len(fn),
        "precision": _ratio(tp, tp + len(fp)),
        "recall": _ratio(tp, tp + len(fn)),
        "false_positive_ids": sorted(fp),
        "false_negative_ids": sorted(fn),
    }


def evaluate(split, model, ratings):
    _fields(split, ("tuning", "control"))
    tuning, tuning_artists = _group(split["tuning"])
    control, control_artists = _group(split["control"])
    overlap = tuning & control
    if overlap:
        raise ValueError("Совпали записи " + ", ".join(sorted(overlap)))
    shared = tuning_artists & control_artists
    if shared:
        raise ValueError("Совпали исполнители " + ", ".join(sorted(shared)))

    _fields(model, ("version", "predictions"))
    version, predictions = model["version"], model["predictions"]
    if type(version) is not int or version <= 0:
        raise ValueError("Версия модели должна быть положительным целым числом")
    for mapping in (predictions, ratings):
        if not isinstance(mapping, dict) or not mapping.keys() <= control:
            raise ValueError("Ожидается словарь по ID контрольных записей")
    for track, labels in predictions.items():
        if (
            not isinstance(labels, list)
            or not all(isinstance(s, str) and s in LABELS for s in labels)
            or len(set(labels)) != len(labels)
        ):
            raise ValueError(f"Некорректные или повторные метки для {track!r}")
    for track, votes in ratings.items():
        _fields(votes, TARGETS)
        if any(v is not None and type(v) is not bool for v in votes.values()):
            raise ValueError(f"Оценки для {track!r} должны быть true, false или null")

    n = len(control)
    labeled = sum(bool(tags) for tags in predictions.values())
    targeted = sum(not set(tags).isdisjoint(TARGETS) for tags in predictions.values())
    return {
        "version": version,
        "tuning_tracks": len(tuning),
        "tuning_artists": len(tuning_artists),
        "control_tracks": n,
        "control_artists": len(control_artists),
        "analysis_coverage": len(predictions) / n,
        "any_label_coverage": labeled / n,
        "target_coverage": targeted / n,
        "missing_analysis": sorted(control - predictions.keys()),
        "empty_predictions": sorted(t for t, tags in predictions.items() if not tags),
        "categories": {k: _metrics(k, control, predictions, ratings) for k in TARGETS},
    }


def compare(split, model, ratings, baseline):
    """Compare errors only where both versions returned a result and listeners voted."""
    current = evaluate(split, model, ratings)
    original = evaluate(split, baseline, ratings)
    if current["version"] == original["version"]:
        raise ValueError("Для сравнения нужны разные версии модели")
    a, b = baseline["predictions"], model["predictions"]
    common = a.keys() & b.keys()
    categories = {}
    for label in TARGETS:
        paired = {t: v for t, v in ratings.items() if t in common and v[label] is not None}
        before = _metrics(label, paired, {t: a[t] for t in paired}, paired)
        after = _metrics(label, paired, {t: b[t] for t in paired}, paired)
        changes = {}
        for field in ("false_positive_ids", "false_negative_ids"):
            old, new = set(before[field]), set(after[field])
            changes["fixed_" + field] = sorted(old - new)
            changes["new_" + field] = sorted(new - old)
        categories[label] = {
            "paired_tracks": len(paired),
            "baseline": before,
            "current": after,
            **changes,
        }
    return {
        "baseline": original,
        "current": current,
        "common_analysis": len(common),
        "lost_analysis": sorted(a.keys() - b.keys()),
        "gained_analysis": sorted(b.keys() - a.keys()),
        "paired": categories,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("split", type=Path, help="Состав выборок настройки и контроля")
    parser.add_argument("model", type=Path, help="Версия модели и вычисленные метки")
    parser.add_argument("ratings", type=Path, help="Итоговые оценки слушателей")
    parser.add_argument("--baseline", type=Path, help="Предсказания исходной версии для сравнения")
    args = parser.parse_args()
    try:
        paths = [args.split, args.model, args.ratings]
        if args.baseline is not None:
            paths.append(args.baseline)
        docs = [
            json.loads(p.read_text(encoding="utf-8-sig"), object_pairs_hook=_unique) for p in paths
        ]
        report = evaluate(*docs) if args.baseline is None else compare(*docs)
    except (OSError, ValueError) as error:
        parser.exit(2, f"Ошибка проверки. {error}\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
