"""Select a bounded library and apply page limits to the ranked candidates."""

from bisect import bisect_right
from collections import Counter, defaultdict, deque
from collections.abc import Sequence
from hashlib import sha256
from itertools import accumulate
from uuid import UUID

from autplay.domain.recommendations import PipelineDefinition, ScoredCandidate, SnapshotTrack


def balanced_library(
    tracks: Sequence[SnapshotTrack],
    *,
    seed: int,
    page_size: int,
    limit: int,
    queued: frozenset[UUID] = frozenset(),
    expanded: bool = False,
    rotate_liked: bool = False,
) -> tuple[SnapshotTrack, ...]:
    """Rotate songs within artists and give each artist a turn before extra cuts.

    The baseline gives a liked track a full point, far more than its exploration
    component. Budget likes against the opening 20 slots, then draw from the rest of
    the library. Spare capacity still goes to likes when alternatives run out.
    Recent manual plays win the tie within the artist's catalog. They still
    share the same budget and rotation as other tracks of that preference.
    """
    if len(tracks) <= limit:
        return tuple(sorted(tracks, key=lambda t: t.recording_id))
    slots: Counter[tuple[bool, str]] = Counter()
    order = sorted(
        tracks,
        key=lambda t: (
            t.favorites_play_age_ms is None,
            t.favorites_play_age_ms or 0,
            sha256(f"wave:{seed}:{t.recording_id}".encode()).digest(),
        ),
    )
    buckets: list[tuple[int, bytes, SnapshotTrack]] = []
    history: list[SnapshotTrack] = []
    for track in order:
        if track.recording_id in queued:
            history.append(track)
            continue
        key = (track.preference == "LIKED", track.diversity_artist_key or track.artist_key)
        # A returning artist with a different liked representative should not
        # keep the same losing position every day for a repeated session seed.
        ticket = f"artist:{seed}:{key[1]}"
        if rotate_liked and key[0]:
            ticket += f":{track.recording_id}"
        priority = sha256(ticket.encode()).digest()
        buckets.append((slots[key], priority, track))
        slots[key] += 1
    # Draw once per artist, independently of the size of their discography.
    buckets.sort(key=lambda pair: (pair[0], pair[1]))
    likes: list[SnapshotTrack] = []
    others: list[SnapshotTrack] = []
    for _, _, track in buckets:
        (likes if track.preference == "LIKED" else others).append(track)
    if expanded:
        selected = _expanded_library(likes, others, page_size=page_size, limit=limit)
        return tuple(sorted((selected + history)[:limit], key=lambda t: t.recording_id))
    # Fetching a longer buffer must not turn its opening into all Favorites.
    reserve = (min(page_size, 20) + 3) // 4
    # Reserve enough distinct choices for ranking before filling the larger
    # snapshot. A thousand neutral cuts of one album can fill just one slot.
    pool = likes[:reserve] + others + likes[reserve:]
    first: list[SnapshotTrack] = []
    rest: list[SnapshotTrack] = []
    artists: Counter[str] = Counter()
    releases: set[str] = set()
    for track in pool:
        artist = track.diversity_artist_key or track.artist_key
        if (
            len(first) >= page_size
            or artists[artist] >= 2
            or (track.release_key is not None and track.release_key in releases)
        ):
            rest.append(track)
            continue
        first.append(track)
        artists[artist] += 1
        if track.release_key is not None:
            releases.add(track.release_key)
    # The representation can still learn from queued tracks in spare slots.
    # CPU 5 and 6 exclude them from every generator before applying its budget.
    selection = (first + rest + history)[:limit]
    return tuple(sorted(selection, key=lambda t: t.recording_id))


def _like_budget(limit: int) -> int:
    return (min(limit, 20) + 3) // 4


def _artist(track: SnapshotTrack) -> str:
    return track.diversity_artist_key or track.artist_key


def _spread_likes(likes: list[SnapshotTrack]) -> list[SnapshotTrack]:
    """Interleave releases within each artist, and artists within compilations."""
    releases: Counter[str] = Counter()
    cuts: list[tuple[int, SnapshotTrack]] = []
    for track in likes:
        release = track.release_key
        cuts.append((releases[release] if release is not None else 0, track))
        if release is not None:
            releases[release] += 1
    artists: Counter[str] = Counter()
    rounds: list[tuple[int, SnapshotTrack]] = []
    for release_turn, track in sorted(cuts, key=lambda pair: pair[0]):
        artist = _artist(track)
        rounds.append((max(release_turn, artists[artist]), track))
        artists[artist] += 1
    return [t for _, t in sorted(rounds, key=lambda pair: pair[0])]


def _expanded_library(
    likes: list[SnapshotTrack], others: list[SnapshotTrack], *, page_size: int, limit: int
) -> list[SnapshotTrack]:
    budget = max(_like_budget(page_size), limit // 16)
    likes = _spread_likes(likes)
    # Protect a playable page before spending spare slots on taste evidence.
    # Reserving 64 likes first can crowd out the few usable neutral releases.
    pool = likes + others
    page = _page_indices(pool, limit=min(page_size, limit), artist_cap=2, release_cap=1)
    reserved = set(page)
    remaining = max(0, budget - sum(i < len(likes) for i in page))
    extra = [t for i, t in enumerate(likes) if i not in reserved]
    neutral = [t for i, t in enumerate(others, len(likes)) if i not in reserved]
    return [pool[i] for i in page] + extra[:remaining] + neutral + extra[remaining:]


def select_diverse_page(
    ordered: Sequence[ScoredCandidate], *, limit: int, pipeline: PipelineDefinition
) -> list[ScoredCandidate]:
    """Keep hard diversity limits across the whole page, including any continuation."""
    segmented = any(c.kind == "reranker" and c.version == "5" for c in pipeline.components)
    if segmented:
        unique: dict[UUID, ScoredCandidate] = {}
        for item in ordered:
            unique.setdefault(item.candidate.recording_id, item)
        ordered = tuple(unique.values())
    select = _segmented_page if segmented else _page_indices
    indices = select(
        [item.candidate.track for item in ordered],
        limit=limit,
        artist_cap=pipeline.max_artist_repeat,
        release_cap=pipeline.max_release_repeat,
    )
    return [ordered[i] for i in indices]


def _segmented_page(
    tracks: Sequence[SnapshotTrack], *, limit: int, artist_cap: int, release_cap: int
) -> list[int]:
    """Give the opening and buffer independent like ceilings without reserving slots."""
    limit = min(limit, len(tracks))
    if limit > 20:
        head = _ranked_page(tracks, 20, _like_budget(20), artist_cap, release_cap)
        if len(head) == 20:
            # Start again at the top so strong likes skipped in the opening can
            # win a later slot. The opening still owns its artists and releases.
            page = _ranked_page(
                tracks, limit, (limit - 20 + 3) // 4, artist_cap, release_cap, prefix=head
            )
            if len(page) == limit:
                return page

    # A conflict may need a swap across the boundary. Recover a feasible page
    # globally, then split it without changing its membership or hard limits.
    page = _page_indices(tracks, limit=limit, artist_cap=artist_cap, release_cap=release_cap)
    size = len(page)
    if size < limit:
        # Hard limits determined a shorter attainable length. Reapply the
        # ceilings to that length, including pages that now fit in the opening.
        return _segmented_page(tracks, limit=size, artist_cap=artist_cap, release_cap=release_cap)
    if size <= 20:
        return page
    likes = sum(tracks[i].preference == "LIKED" for i in page)
    tail_budget = (size - 20 + 3) // 4
    # Only relax the opening when fewer than 15 neutral tracks are available.
    max_likes = max(_like_budget(20), 20 - (size - likes))
    min_likes = min(max_likes, max(0, likes - tail_budget))
    remaining = {True: max_likes, False: 20 - min_likes}
    head = []
    tail: list[int] = []
    for i in page:
        liked = tracks[i].preference == "LIKED"
        if len(head) < 20 and remaining[liked]:
            head.append(i)
            remaining[liked] -= 1
        else:
            tail.append(i)
    return head + tail


def rotate_opening(selected: Sequence[ScoredCandidate], *, seed: int) -> list[ScoredCandidate]:
    """Reorder only the first 20, keeping all scores, page limits and tail positions."""
    opening = selected[:20]
    size = len(opening)
    if size < 2:
        return list(selected)

    lanes: dict[bool, list[ScoredCandidate]] = {False: [], True: []}
    for item in opening:
        lanes[item.candidate.track.preference == "LIKED"].append(item)

    # Spread the actual count over the available slots. Five likes in twenty
    # start on one of four phases, while a short or all-liked page still fits.
    phase = int.from_bytes(sha256(f"opening:phase:{seed}".encode()).digest()) % size
    likes = len(lanes[True])
    pattern = [(phase + i * likes) % size < likes for i in range(size)]
    artists = {_artist(item.candidate.track) for item in opening}
    preview = min(7, len(artists))
    seen: set[str] = set()
    result: list[ScoredCandidate] = []
    for slot in range(size):
        liked = pattern[slot]
        if slot < preview:
            fresh = {
                kind: {_artist(item.candidate.track) for item in lane} - seen
                for kind, lane in lanes.items()
            }
            if not fresh[liked]:
                # This lane has exhausted its distinct artists. Trade with the
                # next opposite slot to keep the longest possible unique start.
                swap = pattern.index(not liked, slot + 1)
                pattern[slot], pattern[swap] = pattern[swap], pattern[slot]
                liked = pattern[slot]
            allowed = fresh[liked]
            # Leave shared performers for the other lane when it needs all of them.
            if len(fresh[not liked]) <= pattern[slot + 1 : preview].count(not liked):
                allowed = allowed - fresh[not liked] or allowed
        else:
            allowed = artists - {_artist(result[-1].candidate.track)}
        lane = lanes[liked]
        choices = [i for i, item in enumerate(lane) if _artist(item.candidate.track) in allowed]
        index = _opening_draw(choices or range(len(lane)), seed, slot)
        item = lane.pop(index)
        result.append(item)
        seen.add(_artist(item.candidate.track))
    result.extend(selected[size:])
    return result


def spread_continuation(selected: list[ScoredCandidate]) -> list[ScoredCandidate]:
    """Continue the opening cadence without changing either segment's membership."""
    if len(selected) <= 21:
        return selected
    lanes: dict[bool, list[ScoredCandidate]] = {False: [], True: []}
    for item in selected[20:]:
        lanes[item.candidate.track.preference == "LIKED"].append(item)
    size = len(selected) - 20
    likes = len(lanes[True])
    if likes in {0, size}:
        return selected
    # Each slot accrues likes/size of a turn. Credit the distance since
    # the last opening like so the two segments don't start a new streak.
    result = selected[:20]
    phase = (size - likes) // 2
    for gap, item in enumerate(reversed(result)):
        if item.candidate.track.preference == "LIKED":
            phase = min(size - likes, gap * likes)
            break
    ranked = {kind: iter(items) for kind, items in lanes.items()}
    for _ in range(size):
        phase += likes
        result.append(next(ranked[phase >= size]))
        phase %= size
    return result


def _opening_draw(choices: Sequence[int], seed: int, slot: int) -> int:
    """Draw by descending rank with integer weights, keeping every track in play."""
    count = len(choices)
    # The strongest remaining candidate has up to three times the weight of the last.
    totals = list(accumulate(count + 2 * rank for rank in reversed(range(count))))
    ticket = int.from_bytes(sha256(f"opening:draw:{seed}:{slot}".encode()).digest()) % totals[-1]
    return choices[bisect_right(totals, ticket)]


def _page_indices(
    tracks: Sequence[SnapshotTrack], *, limit: int, artist_cap: int, release_cap: int
) -> list[int]:
    budget = _like_budget(limit)
    limit = min(limit, len(tracks))
    if not limit:
        return []
    chosen = _ranked_page(tracks, limit, budget, artist_cap, release_cap)
    if len(chosen) == limit:
        return chosen

    # A compilation or one performer's catalog often exhausts all alternatives.
    # Tighten both bounds before attempting any swaps between artists and releases.
    def capacity(items: Sequence[SnapshotTrack]) -> int:
        artists = Counter(_artist(t) for t in items)
        releases = Counter(t.release_key for t in items if t.release_key is not None)
        return min(
            sum(min(n, artist_cap) for n in artists.values()),
            len(items) - sum(max(0, n - release_cap) for n in releases.values()),
        )

    target = min(limit, capacity(tracks))
    if len(chosen) == target:
        return chosen
    alternatives = capacity([t for t in tracks if t.preference != "LIKED"])
    if target - alternatives > budget:
        chosen = _ranked_page(tracks, target, target - alternatives, artist_cap, release_cap)
        if len(chosen) == target:
            return chosen
    return _recover_page(tracks, target, artist_cap, release_cap)


def _ranked_page(
    tracks: Sequence[SnapshotTrack],
    limit: int,
    budget: int,
    artist_cap: int,
    release_cap: int,
    *,
    prefix: Sequence[int] = (),
) -> list[int]:
    artists = Counter(_artist(tracks[i]) for i in prefix)
    releases = Counter(r for i in prefix if (r := tracks[i].release_key) is not None)
    reserved = set(prefix)
    chosen = list(prefix)
    for i, track in enumerate(tracks):
        if i in reserved:
            continue
        artist, release = _artist(track), track.release_key
        if artists[artist] >= artist_cap or (
            release is not None and releases[release] >= release_cap
        ):
            continue
        if track.preference == "LIKED":
            if budget == 0:
                continue
            budget -= 1
        artists[artist] += 1
        if release is not None:
            releases[release] += 1
        chosen.append(i)
        if len(chosen) == limit:
            break
    return chosen


def _recover_page(
    tracks: Sequence[SnapshotTrack], limit: int, artist_cap: int, release_cap: int
) -> list[int]:
    """Resolve conflicting artist and release slots only when the ranked pass falls short.

    Each track connects an artist to a release. A full release may give up a track
    if its artist can move to another release. Successive cheapest augmenting paths
    maximize page size, then minimize required likes, then prefer earlier ranks.
    """
    by_artist: defaultdict[str, list[int]] = defaultdict(list)
    costs: list[int] = []
    for i, track in enumerate(tracks):
        by_artist[_artist(track)].append(i)
        costs.append(i + (len(tracks) * limit if track.preference == "LIKED" else 0))
    chosen: set[int] = set()
    while len(chosen) < limit:
        artists: Counter[str] = Counter()
        releases: defaultdict[str, list[int]] = defaultdict(list)
        for i in sorted(chosen):
            artists[_artist(tracks[i])] += 1
            release = tracks[i].release_key
            if release is not None:
                releases[release].append(i)
        distance = {a: 0 for a in by_artist if artists[a] < artist_cap}
        paths: dict[str, tuple[int, ...]] = {a: () for a in distance}
        queue = deque(distance)
        best: tuple[int, tuple[int, ...]] | None = None
        while queue:
            artist = queue.popleft()
            for i in by_artist[artist]:
                if i in chosen:
                    continue
                cost = distance[artist] + costs[i]
                release = tracks[i].release_key
                if release is None or len(releases[release]) < release_cap:
                    if best is None or cost < best[0]:
                        best = (cost, (*paths[artist], i))
                    continue
                for j in releases[release]:
                    previous = _artist(tracks[j])
                    delta = cost - costs[j]
                    if previous not in distance or delta < distance[previous]:
                        distance[previous] = delta
                        paths[previous] = (*paths[artist], i, j)
                        queue.append(previous)
        if best is None:
            break
        chosen.symmetric_difference_update(best[1])
    return sorted(chosen)
