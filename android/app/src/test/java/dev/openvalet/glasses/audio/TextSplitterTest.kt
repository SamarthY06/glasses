package dev.openvalet.glasses.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextSplitterTest {
    @Test
    fun shortTextIsOnePart() {
        assertEquals(listOf("Hello there."), TextSplitter.split("  Hello there.  "))
        assertEquals(emptyList<String>(), TextSplitter.split("   "))
    }

    @Test
    fun splitsAtSentenceEnds() {
        val parts = TextSplitter.split("One two. Three four! Five six?", max = 12)
        assertEquals(listOf("One two.", "Three four!", "Five six?"), parts)
    }

    @Test
    fun fallsBackToWhitespaceThenHardCut() {
        assertEquals(listOf("aaaa bbbb", "cccc"), TextSplitter.split("aaaa bbbb cccc", max = 10))
        assertEquals(listOf("abcde", "fghij", "k"), TextSplitter.split("abcdefghijk", max = 5))
    }

    @Test
    fun everyPartRespectsLimitAndNothingIsLost() {
        val text = (1..800).joinToString(" ") { "Sentence number $it." }
        val parts = TextSplitter.split(text)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length <= TextSplitter.DEFAULT_MAX })
        assertEquals(text.replace(" ", ""), parts.joinToString("").replace(" ", ""))
    }

    @Test
    fun splitsAtNewlines() {
        assertEquals(listOf("line one", "line two"), TextSplitter.split("line one\nline two", max = 12))
    }
}
