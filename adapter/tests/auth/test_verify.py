from __future__ import annotations

from glasses_adapter.auth.verify import extract_bearer, verify_token

TOKEN = "Jx3kQ9vB2mN7pL4sT8wY1zA6cE0fH5gK3jR9uV2xD7o"


def test_extract_bearer() -> None:
    assert extract_bearer(f"Bearer {TOKEN}") == TOKEN
    assert extract_bearer(None) is None
    assert extract_bearer("") is None
    assert extract_bearer(f"bearer {TOKEN}") is None
    assert extract_bearer(f"Basic {TOKEN}") is None
    assert extract_bearer(f"Bearer {TOKEN} extra") is None
    assert extract_bearer("Bearer " + "a" * 600) is None


def test_verify() -> None:
    assert verify_token(TOKEN, TOKEN)
    assert not verify_token(TOKEN[:-1] + "x", TOKEN)
    assert not verify_token(None, TOKEN)
    assert not verify_token("", TOKEN)
