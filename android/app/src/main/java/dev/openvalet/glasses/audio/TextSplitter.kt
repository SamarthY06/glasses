package dev.openvalet.glasses.audio

/**
 * Splits text for `TextToSpeech.speak`, which rejects input longer than
 * `getMaxSpeechInputLength()` (4000). Cuts at the last sentence end before the limit, else the
 * last whitespace, else hard at the limit. Pure.
 */
object TextSplitter {
    const val DEFAULT_MAX = 3_900

    fun split(text: String, max: Int = DEFAULT_MAX): List<String> {
        require(max > 0) { "max must be positive" }
        val parts = ArrayList<String>()
        var rest = text.trim()
        while (rest.length > max) {
            val window = rest.substring(0, max)
            var cut = lastSentenceEnd(window)
            if (cut <= 0) cut = window.lastIndexOf(' ').let { if (it > 0) it + 1 else -1 }
            if (cut <= 0) cut = max
            val head = rest.substring(0, cut).trim()
            if (head.isNotEmpty()) parts += head
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) parts += rest
        return parts
    }

    /** Index just after the last ". ", "! ", "? " (or newline) in [s], or -1. */
    private fun lastSentenceEnd(s: String): Int {
        for (i in s.length - 2 downTo 0) {
            val c = s[i]
            if ((c == '.' || c == '!' || c == '?') && s[i + 1].isWhitespace()) return i + 1
            if (c == '\n') return i + 1
        }
        return -1
    }
}
