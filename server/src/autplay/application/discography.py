"""Resumable public MusicBrainz edition index for owner-scoped downloads."""

from collections.abc import Callable
from datetime import date, datetime, timedelta
from typing import Any
from uuid import UUID, uuid4

from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.models import CatalogBrowsePageRow
from autplay.application.artist_overview import release_window
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal

type Document = dict[str, Any]

# Only public descriptors can cross an account boundary. Never store a resolved
# source, a Vault decision, a search receipt or an operation in this index.
_TRACK_FIELDS = (
    "entity_id",
    "recording_id",
    "release_id",
    "title",
    "recording_title",
    "artist",
    "duration_ms",
    "download_search_query",
    "disambiguation",
    "release_date",
    "disc_number",
    "track_number",
)
_VERSION_FIELDS = (
    "release_date",
    "title",
    "artist",
    "release_group_id",
    "country",
    "disambiguation",
)


def _key(artist: str) -> str:
    return f"musicbrainz:discography-v1:{artist}"


def _incomplete() -> MusicError:
    return MusicError(
        "catalog_discography_incomplete",
        "The provider returned an incomplete discography.",
        503,
        retryable=True,
    )


def _begin(cache: CatalogPageCache, scope: Document, now: datetime) -> Document:
    artist = scope["id"]
    saved = cache.saved(_key(artist))
    previous: Document = saved[0] if saved else {}
    scan: Document = {
        "step": "preflight" if previous else "tracks",
        "day": now.date().isoformat(),
        "previous": previous,
        "deep": bool(scope.get("deep_check")),
        "changes": {},
        "editions": {},
    }
    if not previous and not scan["deep"]:
        overview = cache.saved(f"musicbrainz:artist-overview-v1:{artist}")
        if overview and now - overview[1] < timedelta(minutes=10):
            data = overview[0]
            if (
                data.get("baseline_day") == scan["day"]
                and not data.get("retry_at")
                and data.get("delta_offset") is None
                and data.get("checked_day") == scan["day"]
            ):
                for field in ("tracks", "releases"):
                    page = data.get(field)
                    if (
                        isinstance(page, dict)
                        and not page["truncated"]
                        and page["next_offset"] is None
                    ):
                        scan[field] = page
    return scan


def _plan(scan: Document, recordings: Document) -> None:
    old = scan["previous"].pop("editions", {})
    scan["artist_ids"] = sorted(recordings)
    if set(scan["previous"].get("artist_ids", [])) - recordings.keys():
        # A recording may have been redirected within an otherwise unchanged edition.
        scan["deep"] = True
    current = scan["editions"]
    # Search and browse can be indexed at different times. Never certify a
    # contradictory answer. A removed identifier invalidates old membership.
    if scan["changes"].keys() - current.keys():
        scan["incomplete"] = True
    if old.keys() - current.keys() or scan.get("incomplete"):
        scan["deep"] = True
    pending = []
    lost = set(scan.pop("lost", []))
    for release, edition in current.items():
        prior = old.get(release)
        if (
            not scan["deep"]
            and prior
            and prior["version"] == edition["version"]
            and not any(card["recording_id"] in lost for card in prior["tracks"])
        ):
            current[release] = prior
        else:
            pending.append(release)
    scan["pending"] = sorted(pending)
    scan["step"] = "edition"


def _finish(session: Session, state: Document, now: datetime, add: Callable[..., None]) -> None:
    scan = state.pop("scan")
    editions = scan["editions"]
    for release in sorted(editions, key=lambda key: (editions[key]["version"][0] or "9999", key)):
        edition = editions[release]
        for card in edition["tracks"]:
            if card["credited"] or card["recording_id"] in state["recordings"]:
                add(state, card, official=True, album=edition.get("album"))
    state["phase"] = "inspect"
    state["offset"] = 0
    if scan.get("incomplete"):
        return
    previous = scan["previous"]
    if previous:
        # Revalidate after the external pass in case permissions changed mid-scan.
        state["comparison"] = {
            "already": len(state["recordings"].keys() & set(scan.get("visible", []))),
            "new": len(state["recordings"].keys() - set(previous["ids"])),
        }
    snapshot = {
        "revision": str(uuid4()),
        "checked_day": scan["day"],
        "ids": sorted(state["recordings"]),
        "artist_ids": scan["artist_ids"],
        "editions": editions,
    }
    # Publish in the same transaction as the final page. A late finisher
    # cannot replace a newer snapshot created by a concurrent owner.
    table = CatalogBrowsePageRow
    write = insert(table).values(
        page_key=_key(state["scope"]["id"]), document=snapshot, observed_at=now
    )
    if previous:
        write = write.on_conflict_do_update(
            index_elements=[table.page_key],
            set_={"document": snapshot, "observed_at": now},
            where=table.document["revision"].astext == previous["revision"],
        )
    else:
        write = write.on_conflict_do_nothing(index_elements=[table.page_key])
    session.execute(write)


def advance_discography(
    session: Session,
    discovery: MusicDiscoveryService,
    actor: Principal,
    state: Document,
    now: datetime,
    add: Callable[..., None],
) -> None:
    cache = discovery.page_cache
    assert cache is not None
    if "scan" not in state:
        state["scan"] = _begin(cache, state["scope"], now)
    scan: Document = state["scan"]
    step, offset = scan["step"], state["offset"]
    artist = state["scope"]["id"]
    previous = scan["previous"]
    if step == "preflight":
        ids = previous["ids"]
        batch = ids[offset : offset + 50]
        visible, lost = cache.download_availability(actor.user_id, batch)
        scan.setdefault("lost", []).extend(sorted(lost))
        scan.setdefault("visible", []).extend(sorted(visible))
        state["offset"] += len(batch)
        if state["offset"] >= len(ids):
            scan["step"] = "tracks" if scan["deep"] else "changes"
            state["offset"] = 0
        return

    target = scan["pending"][0] if step == "edition" else artist
    window = None
    if step == "changes":
        window = (
            release_window(date.fromisoformat(previous["checked_day"])),
            date.fromisoformat(scan["day"]),
        )
    page = scan.pop(step, None) if step in {"tracks", "releases"} else None
    if page is None:
        try:
            page = discovery.discography_page(actor, step, UUID(target), offset, window)
        except MusicError as error:
            if step != "edition" or error.code != "music_discovery_entity_not_found":
                raise
            # Keep the existing checkpoint for a withdrawn edition.
            scan["incomplete"] = True
            scan["pending"].pop(0)
            del scan["editions"][target]
            scan.pop("total", None)
            state["offset"] = 0
            if not scan["pending"]:
                _finish(session, state, now, add)
            return
    if "total" in scan and scan["total"] != page["total_count"]:
        # Offsets no longer identify the same rows. Restart once at a safe boundary.
        if state.get("restarted"):
            raise _incomplete()
        state.update(restarted=True, offset=0, recordings={})
        state.pop("scan")
        return
    following = page["next_offset"]
    if (
        page["truncated"]
        or page["offset"] != offset
        or (following is not None and following <= offset)
    ):
        raise _incomplete()
    scan["total"] = page["total_count"]
    cards = page["items"]
    if not isinstance(cards, list) or not all(isinstance(card, dict) for card in cards):
        raise _incomplete()
    if step == "changes":
        for card in cards:
            scan["changes"][card["entity_id"]] = card.get("release_date")
    elif step == "tracks":
        for card in cards:
            add(state, card)
    elif step == "releases":
        for card in cards:
            release = card["entity_id"]
            if release in scan["editions"]:
                raise _incomplete()
            scan["editions"][release] = {
                "version": [card.get(field) for field in _VERSION_FIELDS],
                "tracks": [],
            }
            if release in scan["changes"] and scan["changes"][release] != card.get("release_date"):
                scan["incomplete"] = True
    else:
        edition = scan["editions"][target]
        edition["album"] = page.get("edition_title")
        for card in cards:
            if card["release_id"] != target or not card["recording_id"]:
                raise _incomplete()
            track = {field: card.get(field) for field in _TRACK_FIELDS}
            track["credited"] = any(m["mbid"] == artist for m in card.get("artist_members", []))
            edition["tracks"].append(track)
        if following is None and len(edition["tracks"]) != page["total_count"]:
            raise _incomplete()
    state["offset"] = following or 0
    if following is not None:
        return
    scan.pop("total")
    if step == "changes":
        scan["step"] = "tracks"
    elif step == "tracks":
        scan["step"] = "releases"
    elif step == "releases":
        _plan(scan, state["recordings"])
    else:
        scan["pending"].pop(0)
    if scan["step"] == "edition" and not scan["pending"]:
        _finish(session, state, now, add)
