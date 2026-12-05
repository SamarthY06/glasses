"""The ask text sent to OpenValet: transcript plus Glasses's note (PROTOCOL §9.3, verbatim)."""

from __future__ import annotations

from pathlib import Path

FRAME_NOTE = (
    "\n\n[Glasses: the user is talking through camera glasses and hears you through the glasses speakers. "
    "Their view when they asked is the photo at {path}. If the question is about what they see, open it "
    "with Read first. If the file is not there yet, try once more a moment later; if it is still missing, "
    "say the photo did not come through.]"
)
NO_FRAME_NOTE = (
    "\n\n[Glasses: the user is talking through camera glasses and hears you through the glasses speakers. "
    "There is no photo for this question.]"
)


def build_ask_text(transcript: str, frame_path: Path | None) -> str:
    text = transcript.strip()
    if frame_path is None:
        return text + NO_FRAME_NOTE
    return text + FRAME_NOTE.format(path=str(frame_path))
