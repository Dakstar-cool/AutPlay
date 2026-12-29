"""Repeat keys are local to the captured credits and never supply taste evidence."""

from unittest.mock import Mock

from autplay.adapters.postgresql.recommendation_credits import diversity_credit_keys
from sqlalchemy.orm import Session


def test_unresolved_names_share_a_stable_key_without_joining_placeholders() -> None:
    session = Mock(spec=Session)
    rows = [
        ("one", "Night Radio", None),
        ("two", " NIGHT   radio ", None),
        ("three", "Night\u00a0Radio", None),
        ("four", "Night/Radio", None),
        ("five", "Unknown Artist", None),
        ("six", "<unknown>", None),
        ("seven", " ", None),
    ]
    session.execute.return_value = rows
    credits = [row[0] for row in rows]
    keys = diversity_credit_keys(session, credits, {})
    assert set(keys) == {"one", "two", "three", "four"}
    assert keys["one"] == keys["two"] == keys["three"] != keys["four"]
    assert keys["one"].startswith("name:") and "radio" not in keys["one"]
    session.execute.return_value = reversed(rows)
    assert diversity_credit_keys(session, credits, {}) == keys


def test_text_credits_cannot_bridge_known_namesakes_or_split_a_duo() -> None:
    session = Mock(spec=Session)
    rows = [
        ("incomplete", "Same", "second"),
        ("tag", "Same", None),
        ("confirmed", "Same", "first"),
        ("duo", "A + B", "a"),
        ("duo-tag", "a + b", None),
        ("duo-reversed", "B + A", "b"),
    ]
    acts = {"confirmed": ("first", "guest"), "duo": ("duo:a:b",), "duo-reversed": ("duo:a:b",)}
    session.execute.return_value = rows
    keys = diversity_credit_keys(session, [row[0] for row in rows], acts)
    assert keys["confirmed"] == "first"
    assert keys["incomplete"] == "second"
    assert keys["tag"].startswith("name:")
    assert keys["duo"] == keys["duo-reversed"] == keys["duo-tag"] == "duo:a:b"
    assert "duo-tag" not in acts and "incomplete" not in acts


def test_fully_resolved_credits_need_no_name_lookup() -> None:
    session = Mock(spec=Session)
    assert diversity_credit_keys(session, [], {}) == {}
    acts = {"a": ("solo",), "b": ("solo", "guest")}
    assert diversity_credit_keys(session, acts.keys(), acts) == {"a": "solo", "b": "solo"}
    session.execute.assert_not_called()
