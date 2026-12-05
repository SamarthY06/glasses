from __future__ import annotations

from pathlib import Path

from glasses_adapter.core.prompt import build_ask_text

WITH_FRAME = (
    "What am I looking at?\n\n[Glasses: the user is talking through camera glasses and hears you through the "
    "glasses speakers. Their view when they asked is the photo at /Users/me/.mac-agent/workspace/glasses/frames/"
    "T1234567.jpg. If the question is about what they see, open it with Read first. If the file is not there "
    "yet, try once more a moment later; if it is still missing, say the photo did not come through.]"
)
WITHOUT = (
    "What time is it?\n\n[Glasses: the user is talking through camera glasses and hears you through the glasses "
    "speakers. There is no photo for this question.]"
)


def test_with_frame_snapshot() -> None:
    path = Path("/Users/me/.mac-agent/workspace/glasses/frames/T1234567.jpg")
    assert build_ask_text("What am I looking at?", path) == WITH_FRAME


def test_without_frame_snapshot() -> None:
    assert build_ask_text("  What time is it? ", None) == WITHOUT
