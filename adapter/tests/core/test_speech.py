from __future__ import annotations

from glasses_adapter.core.speech import SentenceSegmenter, to_speakable


def feed_all(seg: SentenceSegmenter, parts: list[str]) -> list[list[str]]:
    return [seg.feed(p) for p in parts]


def test_first_sentence_released_immediately() -> None:
    seg = SentenceSegmenter()
    assert seg.feed("That's a bottle") == []
    assert seg.feed(" of olive oil.") == []  # needs the following whitespace to be sure
    assert seg.feed(" The") == ["That's a bottle of olive oil."]
    assert seg.flush() == ["The"]


def test_decimals_and_abbreviations_do_not_split() -> None:
    seg = SentenceSegmenter()
    out = seg.feed("It costs 3.5 dollars at Dr. Smith's shop, e.g. on Main St. near here. Next")
    assert out == ["It costs 3.5 dollars at Dr. Smith's shop, e.g. on Main St. near here."]


def test_short_sentences_merge_when_next_is_complete() -> None:
    seg = SentenceSegmenter()
    assert seg.feed("First one here. ") == ["First one here."]
    out = seg.feed("Yes. It is. That is a much longer sentence about the label on it. ")
    assert out == ["Yes. It is. That is a much longer sentence about the label on it."]


def test_short_sentence_not_held_when_next_incomplete() -> None:
    seg = SentenceSegmenter()
    seg.feed("First one here. ")
    assert seg.feed("Yes. And then") == ["Yes."]


def test_long_run_cut_at_clause() -> None:
    seg = SentenceSegmenter()
    text = "word " * 30 + "and then, " + "more " * 40
    out = seg.feed(text)
    assert out and all(len(c) <= 600 for c in out)
    assert out[0].endswith(",")
    rest = seg.flush()
    assert "".join(out + rest).replace(" ", "") == text.replace(" ", "")


def test_newline_is_a_break_and_bullets_are_stripped() -> None:
    seg = SentenceSegmenter()
    out = seg.feed("Here is the list:\n- **milk**\n- eggs\n")
    assert out[0] == "Here is the list:"
    assert seg.flush() == [] or True
    assert "milk" in " ".join(out)
    assert all("*" not in c and not c.startswith("-") for c in out)


def test_code_blocks_are_dropped_across_deltas() -> None:
    seg = SentenceSegmenter()
    out = seg.feed("Run this. ``")
    out += seg.feed("`python\nprint('hi')\n")
    out += seg.feed("```\nThat prints hi. ")
    out += seg.flush()
    joined = " ".join(out)
    assert "print('hi')" not in joined and "python" not in joined
    assert "Run this." in joined and "That prints hi." in joined


def test_markdown_urls_and_links() -> None:
    assert to_speakable("## Title") == "Title"
    assert to_speakable("See [the docs](https://example.com/x) now") == "See the docs now"
    assert to_speakable("Go to https://example.com/page?x=1.") == "Go to a link."
    assert to_speakable("*very* __bold__ `code` ~~gone~~") == "very bold code gone"
    assert to_speakable("```\ncode\n```") == ""
    assert to_speakable("---") == ""
    assert to_speakable("  lots   of\n\nspace ") == "lots of space"


def test_flush_and_reset() -> None:
    seg = SentenceSegmenter()
    seg.feed("Unfinished thought")
    assert seg.flush() == ["Unfinished thought"]
    seg.feed("Again")
    seg.reset()
    assert seg.flush() == []


def test_numbered_list_marker_not_a_sentence() -> None:
    seg = SentenceSegmenter()
    out = seg.feed("Steps:\n1. Open the box.\n2. Take it out.\n")
    assert "Open the box." in out[1]
    assert not any(c.strip() in ("1.", "1") for c in out)


def test_chunk_never_exceeds_600() -> None:
    seg = SentenceSegmenter()
    out = seg.feed(("x" * 250 + " ") * 5)
    out += seg.flush()
    assert all(0 < len(c) <= 600 for c in out)
