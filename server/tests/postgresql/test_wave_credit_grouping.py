"""Verify repeat limits across provisional and unstructured catalog credits."""

from uuid import uuid4

from autplay.adapters.postgresql.models import ArtistRow
from autplay.adapters.postgresql.recommendation_credits import (
    credit_acts,
    diversity_credit_keys,
    unstructured_credit_keys,
)
from sqlalchemy import create_engine
from sqlalchemy.orm import Session

from .test_recommendation_credits import _credit


def test_mixed_credit_imports_keep_legacy_behavior_and_respect_namesakes(database_url: str) -> None:
    engine = create_engine(database_url)
    try:
        with Session(engine) as session:
            provisional = [uuid4() for _ in range(3)]
            first, second = uuid4(), uuid4()
            for artist in (*provisional, first, second):
                session.add(
                    ArtistRow(
                        artist_id=artist,
                        name="Shared label",
                        normalized_name="shared label",
                        sort_name="Shared label",
                        identity_status="PROVISIONAL" if artist in provisional else "ACTIVE",
                    )
                )
            session.flush()
            incomplete = [str(_credit(session, (artist, "PRIMARY"))) for artist in provisional]
            unlisted = [str(_credit(session)) for _ in range(2)]
            solo = str(_credit(session, (first, "PRIMARY")))
            guest = str(_credit(session, (second, "PRIMARY"), (provisional[0], "FEATURED")))
            session.flush()

            mixed = incomplete + unlisted
            assert credit_acts(session, mixed) == {}
            # Only the two unlisted rows had a name key in snapshots through v6.
            legacy = unstructured_credit_keys(session, mixed)
            assert set(legacy) == set(unlisted)
            current = diversity_credit_keys(session, mixed, {})
            assert set(current) == set(mixed)
            assert len(set(current.values())) == 1

            ids = [*mixed, solo]
            acts = credit_acts(session, ids)
            assert set(diversity_credit_keys(session, ids, acts).values()) == {str(first)}
            ids.append(guest)
            acts = credit_acts(session, ids)
            assert acts == {solo: (str(first),)}
            resolved = diversity_credit_keys(session, ids, acts)
            assert resolved[solo] == str(first)
            assert resolved[guest] == str(second)
            assert all(resolved[key] == current[key] for key in mixed)
    finally:
        engine.dispose()
