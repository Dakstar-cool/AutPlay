"""Canonical encoding of large, mostly integral recommendation documents."""

import json

import rfc8785

from autplay.domain.recommendations import JsonValue


def _simple(value: JsonValue) -> bool:
    # JSON's key ordering matches UTF-16 for ASCII field names. String values
    # need no restriction. Leave number formatting and validation outside the
    # interoperable integer range to the existing RFC 8785 encoder.
    if isinstance(value, dict):
        return all(
            isinstance(key, str) and key.isascii() and _simple(item) for key, item in value.items()
        )
    if isinstance(value, list):
        return all(_simple(item) for item in value)
    if isinstance(value, int):
        return -(2**53) < value < 2**53
    return value is None or isinstance(value, str)


def canonical_records(value: JsonValue) -> bytes:
    """Keep the original byte representation for input hashes and replays."""
    if not _simple(value):
        return rfc8785.dumps(value)
    return json.dumps(
        value, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":")
    ).encode("utf-8")
