"""Resolve ordered artist IDs and exclusive co-billed duos for one captured universe."""

import unicodedata
from collections import defaultdict
from collections.abc import Collection, Mapping
from hashlib import sha256

from sqlalchemy import text
from sqlalchemy.orm import Session


def unstructured_credit_keys(session: Session, credit_ids: Collection[str]) -> dict[str, str]:
    if not credit_ids:
        return {}
    rows = session.execute(
        text("""
            SELECT c.artist_credit_id,
                   'name:' || encode(
                       sha256(convert_to(lower(trim(c.normalized_name)), 'UTF8')), 'hex'
                   )
            FROM catalog.artist_credit c
            WHERE c.artist_credit_id=ANY(CAST(:credits AS uuid[]))
              AND c.deleted_at IS NULL AND trim(c.normalized_name) <> ''
              AND lower(trim(c.normalized_name)) NOT IN ('unknown', 'unknown artist', '<unknown>')
              AND NOT EXISTS (
                  SELECT FROM catalog.artist_credit_name n
                  WHERE n.artist_credit_id=c.artist_credit_id
              )
        """),
        {"credits": list(credit_ids)},
    )
    return {str(credit): key for credit, key in rows}


def credit_acts(session: Session, credit_ids: Collection[str]) -> dict[str, tuple[str, ...]]:
    if not credit_ids:
        return {}
    rows = session.execute(text(_CREDITS), {"credits": list(credit_ids)})
    return {str(credit): tuple(dict.fromkeys(acts)) for credit, acts in rows}


def diversity_credit_keys(
    session: Session, credit_ids: Collection[str], acts: Mapping[str, tuple[str, ...]]
) -> dict[str, str]:
    """Freeze v7 repeat keys without changing identities or transferring likes.

    A file import can create a provisional artist per track, while another import
    of the same performer has no member rows. Both can share a display name.
    A confirmed lead still distinguishes namesakes even with a provisional guest.
    """
    keys = {credit: acts[credit][0] for credit in credit_ids if acts.get(credit)}
    if len(keys) == len(credit_ids):
        return keys
    rows = session.execute(
        text("""
            SELECT c.artist_credit_id, c.display_name, a.artist_id
            FROM catalog.artist_credit c
            LEFT JOIN LATERAL (
                SELECT n.artist_id, n.role FROM catalog.artist_credit_name n
                WHERE n.artist_credit_id=c.artist_credit_id
                ORDER BY n.position LIMIT 1
            ) lead ON true
            LEFT JOIN catalog.artist a ON a.artist_id=lead.artist_id AND lead.role='PRIMARY'
                AND a.identity_status='ACTIVE' AND a.deleted_at IS NULL
            WHERE c.artist_credit_id=ANY(CAST(:credits AS uuid[])) AND c.deleted_at IS NULL
        """),
        {"credits": list(credit_ids)},
    )
    confirmed: defaultdict[str, set[str]] = defaultdict(set)
    unresolved: dict[str, str] = {}
    for credit_id, display, lead in rows:
        credit = str(credit_id)
        if lead is not None:
            keys.setdefault(credit, str(lead))
        name = " ".join(unicodedata.normalize("NFKC", display).casefold().split())
        if name in {"", "unknown", "unknown artist", "<unknown>", "неизвестный исполнитель"}:
            continue
        if credit in keys:
            confirmed[name].add(keys[credit])
        else:
            unresolved[credit] = name
    for credit, name in unresolved.items():
        # A text credit may join one known act, never bridge two distinct acts.
        matches = confirmed[name]
        keys[credit] = (
            next(iter(matches))
            if len(matches) == 1
            else "name:" + sha256(name.encode()).hexdigest()
        )
    return keys


# Both selection and ranking must distinguish an incomplete credit (NULL members)
# from an unstructured name (no row). Callers scope by credit ID before grouping.
CREDIT_MEMBERS_SQL = """
    SELECT n.artist_credit_id,
           CASE WHEN bool_and(a.identity_status='ACTIVE' AND a.deleted_at IS NULL)
                     AND count(*) <= 100
                THEN array_agg(n.artist_id ORDER BY n.position) END AS members
    FROM catalog.artist_credit_name n
    JOIN catalog.artist a USING (artist_id)
"""

# Release groups count distinct projects, so editions or tracks of a single album
# cannot turn a one-off collaboration into a duo. Check for independent billing
# across the catalog, including recordings outside the user's bounded snapshot.
# Callers supply a bounded set of complete credits in wanted.
CREDIT_ACTS_SQL = r"""
collaborators AS (
    SELECT DISTINCT unnest(members) AS artist_id FROM wanted WHERE cardinality(members)>1
), projects AS (
    SELECT artist_credit_id, count(*) AS releases FROM catalog.release_group
    WHERE deleted_at IS NULL AND artist_credit_id IN (
        SELECT m.artist_credit_id FROM collaborators JOIN catalog.artist_credit_name m
        USING (artist_id)
    )
    GROUP BY artist_credit_id
), project_credits AS (
    SELECT n.artist_credit_id, array_agg(n.artist_id ORDER BY n.artist_id) AS pair,
           p.releases
    FROM projects p JOIN catalog.artist_credit_name n USING (artist_credit_id)
    JOIN catalog.artist_credit c USING (artist_credit_id)
    WHERE c.deleted_at IS NULL GROUP BY n.artist_credit_id, p.releases
    HAVING count(*)=2 AND count(DISTINCT n.artist_id)=2
       AND bool_and(n.role='PRIMARY' AND n.join_phrase !~* '\m(feat|ft|featuring|with)\M')
), pairs AS (
    SELECT pair FROM project_credits GROUP BY pair HAVING sum(releases) >= 2
), duos AS (
    SELECT pair FROM pairs p WHERE NOT EXISTS (
        SELECT FROM catalog.artist_credit_name m
        JOIN catalog.artist_credit c USING (artist_credit_id)
        WHERE m.artist_id=ANY(p.pair) AND c.deleted_at IS NULL AND NOT EXISTS (
            SELECT FROM catalog.artist_credit_name partner
            WHERE partner.artist_credit_id=m.artist_credit_id AND partner.artist_id=ANY(p.pair)
              AND partner.artist_id<>m.artist_id AND partner.role=m.role
              AND NOT EXISTS (
                  SELECT FROM catalog.artist_credit_name boundary
                  WHERE boundary.artist_credit_id=m.artist_credit_id
                    AND boundary.position >= least(m.position, partner.position)
                    AND boundary.position < greatest(m.position, partner.position)
                    AND boundary.join_phrase ~* '\m(feat|ft|featuring|with)\M'
              )
        ) AND (
            EXISTS (SELECT FROM catalog.recording r WHERE r.artist_credit_id=m.artist_credit_id
                    AND r.deleted_at IS NULL)
            OR EXISTS (SELECT FROM projects g WHERE g.artist_credit_id=m.artist_credit_id)
        )
    )
), duo_members AS MATERIALIZED (
    -- Keep the catalog-wide exclusivity check outside the per-credit member loop.
    SELECT unnest(pair) AS artist_id, 'duo:' || array_to_string(pair, ':') AS act FROM duos
)
SELECT w.artist_credit_id,
       array_agg(coalesce(d.act, m.artist_id::text) ORDER BY m.ord) AS acts
FROM wanted w CROSS JOIN LATERAL unnest(w.members) WITH ORDINALITY m(artist_id, ord)
LEFT JOIN duo_members d ON d.artist_id=m.artist_id
GROUP BY w.artist_credit_id
"""

_CREDITS = (
    "WITH credit_members AS ("
    + CREDIT_MEMBERS_SQL
    + """
    JOIN catalog.artist_credit c USING (artist_credit_id)
    WHERE n.artist_credit_id=ANY(CAST(:credits AS uuid[])) AND c.deleted_at IS NULL
    GROUP BY n.artist_credit_id
), wanted AS (SELECT * FROM credit_members WHERE members IS NOT NULL),
"""
    + CREDIT_ACTS_SQL
)
