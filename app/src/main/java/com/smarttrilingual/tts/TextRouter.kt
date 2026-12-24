package com.smarttrilingual.tts

/**
 * Splits mixed Bengali / Arabic / English text into contiguous language runs.
 *
 * Rules:
 *  - Bengali  : U+0980..U+09FF                         -> "bn"
 *  - Arabic   : U+0600..U+06FF, U+0750..U+077F,
 *               U+08A0..U+08FF, U+FB50..U+FDFF,
 *               U+FE70..U+FEFF                         -> "ar"
 *  - Latin/digits: A-Z, a-z, 0-9                        -> "en"
 *  - Spaces and neutral punctuation stay with the preceding run, so words
 *    are not broken apart. Leading neutral characters attach to the first run.
 *  - Emojis and other unsupported symbols are removed.
 */
object TextRouter {

    const val EN = "en"
    const val BN = "bn"
    const val AR = "ar"

    data class Run(val lang: String, val text: String)

    /** Returns the language tag for [c], or null when [c] is neutral punctuation/space. */
    fun classify(c: Char): String? {
        return when {
            c in '\u0980'..'\u09FF' -> BN
            c in '\u0600'..'\u06FF' ||
                c in '\u0750'..'\u077F' ||
                c in '\u08A0'..'\u08FF' ||
                c in '\uFB50'..'\uFDFF' ||
                c in '\uFE70'..'\uFEFF' -> AR
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' -> EN
            else -> null
        }
    }

    /** Removes unsupported emojis/symbols and collapses whitespace. */
    fun normalize(input: String): String {
        val out = StringBuilder(input.length)
        for (c in input) {
            when {
                isSpeakableOrPunctuation(c) -> out.append(c)
                else -> {
                    // Drop the character. Keep a single space so two words do not merge.
                    if (out.isNotEmpty() && out[out.length - 1] != ' ') out.append(' ')
                }
            }
        }
        return out.toString().replace(WHITESPACE, " ").trim()
    }

    /** Splits already-normalized text into contiguous language runs. */
    fun split(text: String): List<Run> {
        val runs = ArrayList<Run>(4)
        var currentLang: String? = null
        val current = StringBuilder()
        val pendingNeutral = StringBuilder()

        for (c in text) {
            val lang = classify(c)
            if (lang == null) {
                // Space or neutral punctuation: attach to the previous run if there is one.
                if (currentLang != null) current.append(c) else pendingNeutral.append(c)
                continue
            }
            if (currentLang == null) {
                currentLang = lang
                current.append(pendingNeutral).append(c)
                pendingNeutral.setLength(0)
            } else if (lang == currentLang) {
                current.append(c)
            } else {
                runs.add(Run(currentLang, current.toString()))
                current.setLength(0)
                current.append(c)
                currentLang = lang
            }
        }
        if (currentLang != null) {
            val tail = current.toString()
            if (hasSpeakableChar(tail)) runs.add(Run(currentLang, tail))
        }
        return runs
    }

    /** Normalizes and splits in one call. */
    fun route(input: String): List<Run> = split(normalize(input))

    private fun hasSpeakableChar(text: String): Boolean = text.any { classify(it) != null }

    private fun isSpeakableOrPunctuation(c: Char): Boolean {
        if (classify(c) != null) return true
        if (c.isWhitespace()) return true
        return when (Character.getType(c).toByte()) {
            Character.NON_SPACING_MARK,
            Character.COMBINING_SPACING_MARK,
            Character.ENCLOSING_MARK,
            Character.CONNECTOR_PUNCTUATION,
            Character.DASH_PUNCTUATION,
            Character.START_PUNCTUATION,
            Character.END_PUNCTUATION,
            Character.INITIAL_QUOTE_PUNCTUATION,
            Character.FINAL_QUOTE_PUNCTUATION,
            Character.OTHER_PUNCTUATION -> true
            else -> false
        }
    }

    private val WHITESPACE = Regex("\\s+")
}
