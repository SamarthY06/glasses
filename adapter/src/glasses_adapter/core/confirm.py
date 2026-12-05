"""Classifies the user's spoken answer to an OpenValet confirmation (PROTOCOL §9.6).

Glasses's own word lists, English in v1. Conservative: anything unclear and short is a "no".
"""

from __future__ import annotations

import re
from typing import Literal

from glasses_adapter.core.speech import to_speakable

Decision = Literal["yes", "no", "change", "stop"]

STOP_PHRASES = ("stop", "cancel", "never mind", "nevermind", "forget it")
AFFIRMATIVES = (
    "yes",
    "yeah",
    "yep",
    "sure",
    "okay",
    "ok",
    "go ahead",
    "do it",
    "send it",
    "confirm",
    "please do",
)
NEGATIONS = ("no", "not", "don't", "dont", "nope", "wait")

_PUNCT = re.compile(r"[^\w\s']+")
_WS = re.compile(r"\s+")


def normalise(text: str) -> str:
    s = text.lower().replace("’", "'")
    s = _PUNCT.sub(" ", s)
    return _WS.sub(" ", s).strip()


def _contains(norm: str, phrase: str) -> bool:
    return re.search(rf"(?<![\w']){re.escape(phrase)}(?![\w'])", norm) is not None


def classify(text: str) -> Decision:
    norm = normalise(text)
    if any(_contains(norm, p) for p in STOP_PHRASES):
        return "stop"
    has_yes = any(_contains(norm, p) for p in AFFIRMATIVES)
    has_neg = any(_contains(norm, p) for p in NEGATIONS) or "n't" in norm
    if has_yes and not has_neg:
        return "yes"
    words = norm.split()
    return "no" if len(words) <= 3 else "change"


def prompt_for(question: str | None, summary: str) -> str:
    """The line the phone speaks: the model's own question if present, else "<summary>, shall I go ahead?"."""
    if question and to_speakable(question):
        return to_speakable(question)
    base = to_speakable(summary).rstrip(" .?!")
    return f"{base}, shall I go ahead?" if base else "Shall I go ahead?"
