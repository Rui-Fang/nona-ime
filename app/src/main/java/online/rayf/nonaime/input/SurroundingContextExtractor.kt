package online.rayf.nonaime.input

import android.view.inputmethod.InputConnection

object SurroundingContextExtractor {

    const val DEFAULT_MAX_CHARS = 8
    const val DEFAULT_MAX_CONTEXT_CHARS = 32
    const val COMMITTED_TAIL_CHARS = 40

    fun committedTail(before: String, appended: String = ""): String =
        extractContext(before + appended, COMMITTED_TAIL_CHARS)

    private fun isZeroWidth(c: Char): Boolean =
        c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\uFEFF'

    private fun isCjkIdeograph(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF)
    }

    /** Extract trailing CJK-only suffix (up to [maxChars]) for legacy/compact callers. */
    fun extract(textBeforeCursor: CharSequence?, maxChars: Int = DEFAULT_MAX_CHARS): String {
        if (textBeforeCursor.isNullOrEmpty() || maxChars <= 0) return ""
        var end = textBeforeCursor.length
        while (end > 0 && isZeroWidth(textBeforeCursor[end - 1])) {
            end--
        }
        if (end == 0) return ""
        var start = end
        var count = 0
        while (start > 0 && count < maxChars) {
            val ch = textBeforeCursor[start - 1]
            if (isZeroWidth(ch)) {
                start--
                continue
            }
            if (!isCjkIdeograph(ch)) {
                break
            }
            start--
            count++
        }
        if (count == 0) return ""
        val sb = StringBuilder(count)
        for (i in start until end) {
            val ch = textBeforeCursor[i]
            if (!isZeroWidth(ch)) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Extract richer current-paragraph context before cursor (up to [maxChars] visible characters,
     * preserving punctuation, digits, English words, and spaces while stopping at line breaks).
     * Used by the Rust engine to feed both full-clause neural rescoring context and trailing CJK 3-gram context.
     */
    fun extractContext(
        textBeforeCursor: CharSequence?,
        maxChars: Int = DEFAULT_MAX_CONTEXT_CHARS
    ): String {
        if (textBeforeCursor.isNullOrEmpty() || maxChars <= 0) return ""
        var start = textBeforeCursor.length
        var count = 0
        while (start > 0 && count < maxChars) {
            val ch = textBeforeCursor[start - 1]
            if (ch == '\n' || ch == '\r' || ch == '\u2028' || ch == '\u2029') break
            if (ch == '\t') {
                start--
                count++
                continue
            }
            if (isZeroWidth(ch) || ch.isISOControl()) {
                start--
                continue
            }
            start--
            count++
        }
        if (count == 0) return ""
        if (start > 0 && start < textBeforeCursor.length && Character.isLowSurrogate(textBeforeCursor[start])) {
            start++
        }
        if (start >= textBeforeCursor.length) return ""
        val sb = StringBuilder(count)
        for (i in start until textBeforeCursor.length) {
            val ch = textBeforeCursor[i]
            if (ch == '\t') {
                sb.append(' ')
            } else if (!isZeroWidth(ch) && !ch.isISOControl()) {
                sb.append(ch)
            }
        }
        return sb.toString().trimStart()
    }

    fun extractBeforeCursor(ic: InputConnection?, maxChars: Int = DEFAULT_MAX_CHARS): String {
        val before = ic?.getTextBeforeCursor(maxChars + 4, 0) ?: return ""
        return extract(before, maxChars)
    }

    fun extractContextBeforeCursor(
        ic: InputConnection?,
        maxChars: Int = DEFAULT_MAX_CONTEXT_CHARS
    ): String {
        val before = ic?.getTextBeforeCursor(maxChars + 8, 0) ?: return ""
        return extractContext(before, maxChars)
    }
}
