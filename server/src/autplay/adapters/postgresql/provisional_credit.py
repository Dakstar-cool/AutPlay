"""Persist separate provisional performer credits when the source declares a collaboration."""

from uuid import UUID

from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models.catalog import (
    ArtistCreditNameRow,
    ArtistCreditRow,
    ArtistRow,
)
from autplay.domain.import_identity import normalize_text


def create_provisional_credit(session: Session, *names: str) -> UUID:
    display = ", ".join(names)
    credit = ArtistCreditRow(display_name=display, normalized_name=normalize_text(display))
    artists = [
        ArtistRow(
            name=name,
            sort_name=name,
            normalized_name=normalize_text(name),
            identity_status="PROVISIONAL",
        )
        for name in names
    ]
    session.add(credit)
    session.add_all(artists)
    session.flush([credit, *artists])
    session.add_all(
        ArtistCreditNameRow(
            artist_credit_id=credit.artist_credit_id,
            position=position,
            artist_id=artist.artist_id,
            credited_name=artist.name,
            join_phrase=", " if position < len(artists) - 1 else "",
            role="PRIMARY",
        )
        for position, artist in enumerate(artists)
    )
    return credit.artist_credit_id
