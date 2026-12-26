package online.rayf.nonaime.input

/**
 * Pure offline helpers for:
 * 1. Smart half-width punctuation after ASCII digits/letters (`3.` / `12:30` / `github.com`).
 * 2. Backspace glide-delete backward chunking (word / clause / extended-grapheme-safe selection steps).
 */
object SmartPunctuation {

    fun transform(text: String, charBeforeCursor: Char?, enabled: Boolean): String {
        if (!enabled || charBeforeCursor == null) return text
        val isAsciiAlphaNum = (charBeforeCursor in '0'..'9') ||
            (charBeforeCursor in 'a'..'z') ||
            (charBeforeCursor in 'A'..'Z')
        if (!isAsciiAlphaNum) return text
        return when (text) {
            "。" -> "."
            "：" -> ":"
            else -> text
        }
    }

    /**
     * Computes cumulative UTF-16 deletion lengths moving backwards from the end of [textBeforeCursor].
     * Each step selects one natural editing unit:
     * - Trailing whitespace + preceding ASCII word (`hello ` -> 6 chars)
     * - A short Chinese clause chunk (2 CJK chars, stopping cleanly at punctuation/newline)
     * - An atomic CRLF newline or extended grapheme cluster (ZWJ / variation-selector / skin-tone / flag emoji)
     */
    fun computeBackwardDeletionSteps(textBeforeCursor: CharSequence, maxSteps: Int = 24): IntArray {
        if (textBeforeCursor.isEmpty() || maxSteps <= 0) return IntArray(0)
        val steps = ArrayList<Int>(minOf(maxSteps, 16))
        var pos = textBeforeCursor.length
        while (pos > 0 && steps.size < maxSteps) {
            val prevPos = pos
            val last = textBeforeCursor[pos - 1]
            when {
                last == '\n' || last == '\r' -> {
                    pos--
                    if (last == '\n' && pos > 0 && textBeforeCursor[pos - 1] == '\r') {
                        pos--
                    }
                }
                last == ' ' || last == '\t' -> {
                    while (pos > 0 && (textBeforeCursor[pos - 1] == ' ' || textBeforeCursor[pos - 1] == '\t')) {
                        pos--
                    }
                    // Include the immediately preceding ASCII word in the same word-delete step
                    if (pos > 0 && isAsciiWordChar(textBeforeCursor[pos - 1])) {
                        while (pos > 0 && isAsciiWordChar(textBeforeCursor[pos - 1])) {
                            pos--
                        }
                    }
                }
                isAsciiWordChar(last) -> {
                    while (pos > 0 && isAsciiWordChar(textBeforeCursor[pos - 1])) {
                        pos--
                    }
                }
                isCjk(last) -> {
                    var taken = 0
                    while (pos > 0 && taken < 2 && isCjk(textBeforeCursor[pos - 1])) {
                        pos--
                        taken++
                    }
                }
                last.code < 0x80 -> {
                    pos--
                }
                else -> {
                    pos = stepBackGraphemeCluster(textBeforeCursor, pos)
                }
            }
            if (pos == prevPos) {
                pos--
            }
            steps.add(textBeforeCursor.length - pos)
        }
        return steps.toIntArray()
    }

    private fun stepBackGraphemeCluster(s: CharSequence, end: Int): Int {
        if (end <= 0) return 0
        var pos = Character.offsetByCodePoints(s, end, -1)
        var cp = Character.codePointAt(s, pos)

        // Regional Indicator pairs (flags such as 🇨🇳🇺🇸): delete 2 indicators per flag using run parity
        if (cp in 0x1F1E6..0x1F1FF) {
            var runStart = pos
            var count = 1
            while (runStart > 0) {
                val prev = Character.offsetByCodePoints(s, runStart, -1)
                val prevCp = Character.codePointAt(s, prev)
                if (prevCp in 0x1F1E6..0x1F1FF) {
                    runStart = prev
                    count++
                } else {
                    break
                }
            }
            return if (count >= 2 && count % 2 == 0) {
                Character.offsetByCodePoints(s, pos, -1)
            } else {
                pos
            }
        }

        // Group trailing extenders (VS15/16, keycap, skin tone, tag chars, combining marks) and ZWJ sequences
        while (pos > 0) {
            val isExtender = cp == 0xFE0F || cp == 0xFE0E || cp == 0x20E3 ||
                cp in 0x1F3FB..0x1F3FF ||
                cp in 0xE0020..0xE007F ||
                isCombiningMark(cp)
            if (isExtender) {
                pos = Character.offsetByCodePoints(s, pos, -1)
                cp = Character.codePointAt(s, pos)
                continue
            }
            val prevPos = Character.offsetByCodePoints(s, pos, -1)
            val prevCp = Character.codePointAt(s, prevPos)
            if (prevCp == 0x200D && prevPos > 0) {
                pos = Character.offsetByCodePoints(s, prevPos, -1)
                cp = Character.codePointAt(s, pos)
                continue
            }
            break
        }
        return pos
    }

    private fun isCombiningMark(cp: Int): Boolean =
        when (Character.getType(cp)) {
            Character.NON_SPACING_MARK.toInt(),
            Character.COMBINING_SPACING_MARK.toInt(),
            Character.ENCLOSING_MARK.toInt() -> true
            else -> false
        }

    private fun isAsciiWordChar(c: Char): Boolean =
        (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c == '\''

    private fun isCjk(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF)
    }
}
