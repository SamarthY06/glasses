"""Turns OpenValet's streamed answer text into speakable sentence chunks (PLAN §5.3)."""

from __future__ import annotations

import re

MAX_CHUNK = 600
MERGE_BELOW = 40
CUT_AFTER = 240

_FENCE_BLOCK = re.compile(r"```.*?(?:```|\Z)", re.S)
_IMAGE = re.compile(r"!\[([^\]]*)\]\([^)]*\)")
_LINK = re.compile(r"\[([^\]]+)\]\([^)]*\)")
_URL = re.compile(r"(?:https?://|www\.)[^\s<>()\[\]]+[^\s<>()\[\].,;:!?'\"]", re.I)
_HEADING = re.compile(r"^\s{0,3}#{1,6}\s+", re.M)
_QUOTE = re.compile(r"^\s{0,3}>\s?", re.M)
_BULLET = re.compile(r"^\s*(?:[-*+•]|\d{1,3}[.)])\s+", re.M)
_HRULE = re.compile(r"^\s*(?:[-*_]\s*){3,}$", re.M)
_BOLD = re.compile(r"(\*\*|__)(?=\S)(.+?)(?<=\S)\1", re.S)
_ITALIC_STAR = re.compile(r"(?<![\w*])\*(?=\S)([^*\n]+?)(?<=\S)\*(?![\w*])")
_ITALIC_UNDER = re.compile(r"(?<![\w_])_(?=\S)([^_\n]+?)(?<=\S)_(?![\w_])")
_STRIKE = re.compile(r"~~(.+?)~~", re.S)
_INLINE_CODE = re.compile(r"`([^`\n]*)`")
_WS = re.compile(r"\s+")
_HAS_WORD = re.compile(r"\w")

_ENDERS = ".!?…"
_CLOSERS = "\"')]}”’»"
_ABBREVIATIONS = frozenset(
    {
        "mr",
        "mrs",
        "ms",
        "dr",
        "st",
        "vs",
        "e.g",
        "i.e",
        "jr",
        "sr",
        "prof",
        "no",
        "approx",
        "fig",
        "mt",
        "inc",
    }
)


def to_speakable(text: str) -> str:
    """Strip markdown, code and URLs so phone TTS reads natural text."""
    s = _FENCE_BLOCK.sub(" ", text)
    s = _IMAGE.sub(r"\1", s)
    s = _LINK.sub(r"\1", s)
    s = _URL.sub("a link", s)
    s = _HRULE.sub(" ", s)
    s = _HEADING.sub("", s)
    s = _QUOTE.sub("", s)
    s = _BULLET.sub("", s)
    s = _INLINE_CODE.sub(r"\1", s)
    for _ in range(2):
        s = _BOLD.sub(r"\2", s)
    s = _STRIKE.sub(r"\1", s)
    s = _ITALIC_STAR.sub(r"\1", s)
    s = _ITALIC_UNDER.sub(r"\1", s)
    s = s.replace("`", "").replace("|", " ").replace("#", " ")
    s = _WS.sub(" ", s).strip()
    if not _HAS_WORD.search(s):
        return ""
    return s[:MAX_CHUNK]


def _is_sentence_end(buf: str, i: int) -> int:
    """If buf[i] ends a sentence, return the index just past the sentence (closers included), else -1.

    Needs the following character to be whitespace, so a sentence at the very end of the buffer is
    only complete once more text (or a flush) arrives.
    """
    j = i + 1
    while j < len(buf) and buf[j] in _CLOSERS:
        j += 1
    if j >= len(buf) or not buf[j].isspace():
        return -1
    if buf[i] == ".":
        start = i
        while start > 0 and not buf[start - 1].isspace():
            start -= 1
        word = buf[start:i].lstrip("(\"'“‘").lower()
        if word in _ABBREVIATIONS:
            return -1
        if len(word) == 1 and word.isalpha() and start > 0 and buf[start - 2 : start - 1] == ".":
            return -1  # an initial run such as "U. S."
        if word.isdigit():
            line_start = buf.rfind("\n", 0, start) + 1
            if not buf[line_start:start].strip():
                return -1  # "1. " list marker at the start of a line
    return j


class SentenceSegmenter:
    """Feed streamed deltas, get complete speakable chunks back as soon as each sentence ends."""

    def __init__(self) -> None:
        self._buf = ""
        self._in_code = False
        self._released_first = False

    def reset(self) -> None:
        self._buf = ""
        self._in_code = False
        self._released_first = False

    def feed(self, delta: str) -> list[str]:
        if not delta:
            return []
        self._buf += delta
        return self._emit(self._take_sentences(final=False))

    def flush(self) -> list[str]:
        sentences = self._take_sentences(final=True)
        self._buf = ""
        self._in_code = False
        return self._emit(sentences)

    # -- internals ---------------------------------------------------------------------

    def _strip_code(self, final: bool) -> list[str]:
        """Remove fenced code from the buffer. Text before an opening fence becomes its own segment."""
        segments: list[str] = []
        while True:
            if self._in_code:
                end = self._buf.find("```")
                if end < 0:
                    keep = len(self._buf) - len(self._buf.rstrip("`"))
                    self._buf = "" if final else self._buf[len(self._buf) - keep :]
                    return segments
                self._buf = self._buf[end + 3 :]
                self._in_code = False
                continue
            start = self._buf.find("```")
            if start < 0:
                return segments
            segments.append(self._buf[:start])
            self._buf = self._buf[start + 3 :]
            self._in_code = True

    def _split(self, text: str, final: bool) -> tuple[list[str], str]:
        out: list[str] = []
        pos = 0
        i = 0
        n = len(text)
        while i < n:
            c = text[i]
            if c == "\n":
                out.append(text[pos:i])
                pos = i + 1
            elif c in _ENDERS:
                end = _is_sentence_end(text, i)
                if end > 0:
                    out.append(text[pos:end])
                    pos = end
                    i = end
                    continue
            i += 1
        rest = text[pos:]
        while len(rest) > CUT_AFTER:
            window = rest[:CUT_AFTER]
            cut = max(window.rfind(","), window.rfind(";"), window.rfind(":"))
            if cut < CUT_AFTER // 3:
                cut = window.rfind(" ")
            if cut <= 0:
                cut = CUT_AFTER - 1
            out.append(rest[: cut + 1])
            rest = rest[cut + 1 :]
        if final:
            out.append(rest)
            rest = ""
        return out, rest

    def _take_sentences(self, final: bool) -> list[str]:
        sentences: list[str] = []
        for seg in self._strip_code(final):
            done, _ = self._split(seg, final=True)
            sentences.extend(done)
        if self._in_code:
            return [s for s in sentences if s.strip()]
        done, rest = self._split(self._buf, final)
        sentences.extend(done)
        # keep a trailing partial fence ("`" or "``") in the buffer until we know what it is
        self._buf = rest
        return [s for s in sentences if s.strip()]

    def _emit(self, sentences: list[str]) -> list[str]:
        speakable = [t for t in (to_speakable(s) for s in sentences) if t]
        chunks: list[str] = []
        i = 0
        if speakable and not self._released_first:
            chunks.append(speakable[0])
            self._released_first = True
            i = 1
        while i < len(speakable):
            cur = speakable[i]
            i += 1
            while len(cur) < MERGE_BELOW and i < len(speakable) and len(cur) + 1 + len(speakable[i]) <= MAX_CHUNK:
                cur = f"{cur} {speakable[i]}"
                i += 1
            chunks.append(cur)
        return chunks
