"""Exercise the Web Push wire format and first-party endpoint validation."""

from base64 import urlsafe_b64decode

import pytest
from cryptography.hazmat.primitives.asymmetric import ec

from autplay.adapters.ntfy_wave_push import NtfyWavePush, _encrypt

PUBLIC_KEY = (
    "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4"
)
AUTH = "BTBZMqHH6r4Tts7J_aSIgg"


def _decode(value: str) -> bytes:
    return urlsafe_b64decode(value + "=" * (-len(value) % 4))


def test_web_push_matches_rfc8291_wire_vector() -> None:
    scalar = int.from_bytes(_decode("yfWPiYE-n46HLnH0KqZOF1fJJU3MYrct3AELtAQ-oRw"), "big")
    sender = ec.derive_private_key(scalar, ec.SECP256R1())
    assert _encrypt(
        b"When I grow up, I want to be a watermelon",
        _decode(PUBLIC_KEY),
        _decode(AUTH),
        sender,
        _decode("DGv6ra1nlYgDCS1FRnbzlw"),
    ) == _decode(
        "DGv6ra1nlYgDCS1FRnbzlwAAEABBBP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27ml"
        "mlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A_yl95bQpu6cVPT"
        "pK4Mqgkf1CXztLVBSt2Ks3oZwbuwXPXLWyouBWLVWGNWQexSgSxsj_Qulcy4a-fN"
    )


def test_only_topics_at_the_configured_https_origin_are_accepted() -> None:
    push = NtfyWavePush("https://push.autplay.test/")
    topic = "upabcdefghijkl"
    endpoint = f"https://push.autplay.test/{topic}"
    assert push.subscription(endpoint, PUBLIC_KEY, AUTH) == (
        topic,
        _decode(PUBLIC_KEY),
        _decode(AUTH),
    )
    assert push.subscription(f"{endpoint}?up=1", PUBLIC_KEY, AUTH)[0] == topic
    for wrong in (
        f"https://other.test/{topic}",
        f"http://push.autplay.test/{topic}",
        f"https://push.autplay.test:444/{topic}",
        f"https://push.autplay.test/{topic}?other=1",
        f"https://push.autplay.test//{topic}",
    ):
        with pytest.raises(ValueError, match="Unexpected Wave push endpoint"):
            push.subscription(wrong, PUBLIC_KEY, AUTH)
