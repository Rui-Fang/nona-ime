/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package online.rayf.nonaime.input.voice

object VoiceTextNormalizer {
    private val metaTagRegex = Regex("""<\|[^|>]+\|>""")
    private val multiSpaceRegex = Regex("""[ \t]{2,}""")
    private val spaceBetweenCjkRegex = Regex("""(?<=[\u3400-\u4dbf\u4e00-\u9fff\u3000-\u303f\uff00-\uffef]) +(?=[\u3400-\u4dbf\u4e00-\u9fff\u3000-\u303f\uff00-\uffef])""")
    private val spaceBeforePunctRegex = Regex(""" +([,.;:!?，。！？：；、])""")
    private val spaceAfterCjkPunctRegex = Regex("""([，。！？：；、]) +""")

    fun normalize(raw: String): String {
        if (raw.isBlank()) return ""
        var text = metaTagRegex.replace(raw, "")
            .replace('\u2581', ' ')
            .trim()
        if (text.isEmpty()) return ""
        text = multiSpaceRegex.replace(text, " ")
        text = spaceBetweenCjkRegex.replace(text, "")
        text = spaceBeforePunctRegex.replace(text, "$1")
        text = spaceAfterCjkPunctRegex.replace(text, "$1")
        return text.trim()
    }
}
