/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package online.rayf.nonaime.input.voice

import timber.log.Timber
import java.io.File
import java.security.MessageDigest

data class EncodedVoiceHotwords(
    val file: File,
    val count: Int,
    val fingerprint: String
)

/**
 * Encodes local user-dictionary & custom-phrase hotwords into exact token
 * sequences verified against a sherpa-onnx model's `tokens.txt` so
 * `modified_beam_search` never sees out-of-vocabulary tokens.
 */
object VoiceHotwordManager {

    private const val HOTWORDS_FILE_NAME = "asr_hotwords.txt"
    private const val SPIECE_UNDERLINE = "\u2581"

    private data class TokensCacheKey(
        val path: String,
        val lastModified: Long,
        val length: Long
    )

    private data class PreparedCacheKey(
        val cacheDirPath: String,
        val tokensKey: TokensCacheKey,
        val maxLines: Int,
        val phrases: List<String>
    )

    private val cacheLock = Any()
    private var cachedTokensKey: TokensCacheKey? = null
    private var cachedTokenSet: Set<String> = emptySet()
    private var cachedPreparedKey: PreparedCacheKey? = null
    private var cachedPreparedResult: EncodedVoiceHotwords? = null

    private fun tokensKeyFor(tokensFile: File): TokensCacheKey? {
        if (!tokensFile.isFile) return null
        return TokensCacheKey(
            path = tokensFile.absolutePath,
            lastModified = tokensFile.lastModified(),
            length = tokensFile.length()
        )
    }

    private fun isCjkIdeograph(c: Char): Boolean {
        val code = c.code
        return (code in 0x4E00..0x9FFF) || (code in 0x3400..0x4DBF)
    }

    fun loadTokenSet(tokensFile: File): Set<String> {
        val key = tokensKeyFor(tokensFile) ?: return emptySet()
        synchronized(cacheLock) {
            if (cachedTokensKey == key && cachedTokenSet.isNotEmpty()) {
                return cachedTokenSet
            }
        }
        val tokens = HashSet<String>(8192)
        tokensFile.bufferedReader(Charsets.UTF_8).useLines { seq ->
            seq.forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty()) return@forEach
                val sp = line.indexOfFirst { it.isWhitespace() }
                val tok = if (sp > 0) line.substring(0, sp) else line
                if (tok.isNotEmpty() && !tok.startsWith("<")) {
                    tokens.add(tok)
                }
            }
        }
        synchronized(cacheLock) {
            cachedTokensKey = key
            cachedTokenSet = tokens
        }
        return tokens
    }

    fun encodePhraseToTokens(phrase: String, tokenSet: Set<String>): String? {
        if (phrase.isBlank() || tokenSet.isEmpty()) return null
        val out = ArrayList<String>(phrase.length)
        var i = 0
        while (i < phrase.length) {
            val c = phrase[i]
            when {
                isCjkIdeograph(c) -> {
                    val s = c.toString()
                    val prefixed = SPIECE_UNDERLINE + s
                    val matched = when {
                        prefixed in tokenSet -> prefixed
                        s in tokenSet -> s
                        else -> return null
                    }
                    out.add(matched)
                    i++
                }
                c in 'A'..'Z' || c in 'a'..'z' -> {
                    val start = i
                    while (i < phrase.length && (phrase[i] in 'A'..'Z' || phrase[i] in 'a'..'z')) {
                        i++
                    }
                    val run = phrase.substring(start, i)
                    val pieces = encodeLatinRunGreedyBpe(run, tokenSet) ?: return null
                    out.addAll(pieces)
                }
                else -> return null
            }
        }
        return if (out.size >= 2) out.joinToString(" ") else null
    }

    /**
     * Greedy longest-prefix SentencePiece/BPE encoder for Latin words:
     * prefers `▁`-prefixed tokens at word start (`pos == 0`) and unprefixed subwords for continuations,
     * falling back to single-letter tokens only when no longer subword matches.
     */
    private fun encodeLatinRunGreedyBpe(run: String, tokenSet: Set<String>): List<String>? {
        val result = ArrayList<String>(4)
        var pos = 0
        val n = run.length
        while (pos < n) {
            var matched: String? = null
            var matchedEnd = pos
            val atWordStart = pos == 0
            for (end in n downTo pos + 1) {
                val sub = run.substring(pos, end)
                val upper = sub.uppercase()
                val lower = sub.lowercase()
                val tok = if (atWordStart) {
                    when {
                        (SPIECE_UNDERLINE + sub) in tokenSet -> SPIECE_UNDERLINE + sub
                        (SPIECE_UNDERLINE + upper) in tokenSet -> SPIECE_UNDERLINE + upper
                        (SPIECE_UNDERLINE + lower) in tokenSet -> SPIECE_UNDERLINE + lower
                        sub in tokenSet -> sub
                        upper in tokenSet -> upper
                        lower in tokenSet -> lower
                        else -> null
                    }
                } else {
                    when {
                        sub in tokenSet -> sub
                        upper in tokenSet -> upper
                        lower in tokenSet -> lower
                        (SPIECE_UNDERLINE + sub) in tokenSet -> SPIECE_UNDERLINE + sub
                        (SPIECE_UNDERLINE + upper) in tokenSet -> SPIECE_UNDERLINE + upper
                        (SPIECE_UNDERLINE + lower) in tokenSet -> SPIECE_UNDERLINE + lower
                        else -> null
                    }
                }
                if (tok != null) {
                    matched = tok
                    matchedEnd = end
                    break
                }
            }
            if (matched == null) return null
            result.add(matched)
            pos = matchedEnd
        }
        return result
    }

    fun encodeTokenLines(tokensFile: File, phrases: List<String>, maxLines: Int = 200): List<String> {
        if (phrases.isEmpty() || maxLines <= 0) return emptyList()
        val tokenSet = loadTokenSet(tokensFile)
        if (tokenSet.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>(minOf(phrases.size, maxLines))
        for (phrase in phrases) {
            val encoded = encodePhraseToTokens(phrase.trim(), tokenSet) ?: continue
            seen.add(encoded)
            if (seen.size >= maxLines) break
        }
        return seen.toList()
    }

    fun prepareHotwordsFile(
        cacheDir: File,
        tokensPath: String,
        phrases: List<String>,
        maxLines: Int = 200
    ): EncodedVoiceHotwords? {
        val target = File(cacheDir, HOTWORDS_FILE_NAME)
        val tokensFile = File(tokensPath)
        val tokensKey = tokensKeyFor(tokensFile)
        val preparedKey = tokensKey?.let {
            PreparedCacheKey(cacheDir.absolutePath, it, maxLines, phrases.toList())
        }
        if (preparedKey != null) {
            synchronized(cacheLock) {
                if (cachedPreparedKey == preparedKey) {
                    val cached = cachedPreparedResult
                    if (cached == null || cached.file.isFile) {
                        return cached
                    }
                }
            }
        }

        val lines = runCatching {
            encodeTokenLines(tokensFile, phrases, maxLines)
        }.onFailure {
            Timber.w(it, "Failed to encode voice hotwords")
        }.getOrDefault(emptyList())

        if (lines.isEmpty()) {
            if (target.exists()) target.delete()
            if (preparedKey != null) {
                synchronized(cacheLock) {
                    cachedPreparedKey = preparedKey
                    cachedPreparedResult = null
                }
            }
            return null
        }

        val content = lines.joinToString("\n", postfix = "\n")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        val needsWrite = !target.isFile || runCatching {
            target.readText(Charsets.UTF_8) != content
        }.getOrDefault(true)

        if (needsWrite) {
            cacheDir.mkdirs()
            val tmp = File(cacheDir, "$HOTWORDS_FILE_NAME.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
        val result = EncodedVoiceHotwords(target, lines.size, digest)
        if (preparedKey != null) {
            synchronized(cacheLock) {
                cachedPreparedKey = preparedKey
                cachedPreparedResult = result
            }
        }
        return result
    }
}
