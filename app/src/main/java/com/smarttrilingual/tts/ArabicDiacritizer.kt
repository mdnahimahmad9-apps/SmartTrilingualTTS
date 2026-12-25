package com.smarttrilingual.tts

/**
 * Pure text helpers for the 2-mode Arabic Tashkeel flow:
 *   - Text that already has harakat is left untouched.
 *   - Plain Arabic text is split into small chunks for the CATT model, because
 *     the encoder attention is quadratic in the number of characters.
 */
object ArabicDiacritizer {

    /** Harakat / tashkeel characters: fathatan..sukun and superscript alef. */
    private val DIACRITICS = Regex("[\\u064B-\\u0652\\u0670]")

    private val ARABIC_LETTER = Regex("[\\u0621-\\u064A]")

    /** Maximum characters sent to one CATT encoder run. */
    const val MAX_CHUNK_CHARS = 180

    fun hasDiacritics(text: String): Boolean = DIACRITICS.containsMatchIn(text)

    fun hasArabicLetters(text: String): Boolean = ARABIC_LETTER.containsMatchIn(text)

    /**
     * Splits [text] into whitespace-separated chunks of at most [maxChars]
     * characters. Words longer than [maxChars] are hard-split.
     */
    fun splitIntoChunks(text: String, maxChars: Int = MAX_CHUNK_CHARS): List<String> {
        val chunks = ArrayList<String>()
        val current = StringBuilder()
        for (word in text.trim().split(Regex("\\s+"))) {
            if (word.isEmpty()) continue
            if (word.length > maxChars) {
                if (current.isNotEmpty()) {
                    chunks.add(current.toString())
                    current.setLength(0)
                }
                var start = 0
                while (start < word.length) {
                    val end = minOf(start + maxChars, word.length)
                    chunks.add(word.substring(start, end))
                    start = end
                }
                continue
            }
            if (current.isEmpty()) {
                current.append(word)
            } else if (current.length + 1 + word.length <= maxChars) {
                current.append(' ').append(word)
            } else {
                chunks.add(current.toString())
                current.setLength(0)
                current.append(word)
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        return chunks
    }
}
