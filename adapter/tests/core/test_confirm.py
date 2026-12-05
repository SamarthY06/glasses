from __future__ import annotations

import pytest

from glasses_adapter.core.confirm import classify, prompt_for


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("yes", "yes"),
        ("Yes, go ahead!", "yes"),
        ("yeah do it", "yes"),
        ("OK", "yes"),
        ("sure", "yes"),
        ("please do", "yes"),
        ("send it", "yes"),
        ("no", "no"),
        ("nope", "no"),
        ("not now", "no"),
        ("wait", "no"),
        ("yes wait", "no"),
        ("don't", "no"),
        ("hmm", "no"),
        ("", "no"),
        ("stop", "stop"),
        ("cancel that", "stop"),
        ("never mind", "stop"),
        ("forget it, yes", "stop"),
        ("no, send it to Priya instead", "change"),
        ("make it say twenty minutes", "change"),
        ("yes but don't mention the meeting", "change"),
    ],
)
def test_classify(text: str, expected: str) -> None:
    assert classify(text) == expected


def test_prompt_for() -> None:
    assert prompt_for("Delete the draft to **Bob**?", "Delete draft") == "Delete the draft to Bob?"
    assert prompt_for(None, "Send email") == "Send email, shall I go ahead?"
    assert prompt_for("", "Send email.") == "Send email, shall I go ahead?"
    assert prompt_for(None, "") == "Shall I go ahead?"
