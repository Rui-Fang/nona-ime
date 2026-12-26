package online.rayf.nonaime.input.candidates

import online.rayf.nonaime.engine.EngineCandidate
import java.util.Calendar
import java.util.Locale

/**
 * Generates offline dynamic date/time candidates and curated semantic Emoji candidates
 * without disturbing underlying Rust engine candidate indices.
 */
object DynamicCandidateProvider {

    /**
     * Visual candidate item carrying its original Rust [engineIndex] (`-1` for locally synthesized
     * direct-commit items such as offline Emoji or Date/Time suggestions).
     */
    data class ResolvedCandidate(
        val engineIndex: Int,
        val candidate: EngineCandidate
    )

    private val chineseWeekdays = arrayOf(
        "", "星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"
    )

    private val todayZh = setOf("日期", "今天", "今日")
    private val todayAscii = setOf("riqi", "jintian", "jinri", "date", "today")
    private val tomorrowZh = setOf("明天", "明日")
    private val tomorrowAscii = setOf("mingtian", "mingri", "tomorrow")
    private val yesterdayZh = setOf("昨天", "昨日")
    private val yesterdayAscii = setOf("zuotian", "zuori", "yesterday")
    private val timeZh = setOf("时间", "现在", "几点")
    private val timeAscii = setOf("shijian", "xianzai", "jidian", "time")
    private val weekdayZh = setOf("星期", "星期几", "周几", "礼拜")
    private val weekdayAscii = setOf("xingqi", "zhouji", "libai", "weekday")
    private val yearZh = setOf("今年", "年份")
    private val yearAscii = setOf("jinnian", "year")

    /**
     * Returns dynamic local-clock Date/Time candidates when top Chinese candidates or ASCII query
     * match date/time keywords (`日期`, `今天`, `明天`, `昨天`, `时间`, `现在`, `星期`, `周几`).
     * Allocates [Calendar] lazily only after a keyword actually matches.
     */
    fun matchDateTime(
        candidateDisplays: List<String>,
        rawQuery: String,
        calendar: Calendar? = null
    ): List<EngineCandidate> {
        val topCount = minOf(candidateDisplays.size, 3)
        val q = rawQuery.trim().lowercase().replace("'", "")

        fun hasTrigger(zhSet: Set<String>, asciiSet: Set<String>): Boolean {
            if (q.isNotEmpty() && q in asciiSet) return true
            for (i in 0 until topCount) {
                if (candidateDisplays[i].trim() in zhSet) return true
            }
            return false
        }

        val kind = when {
            hasTrigger(todayZh, todayAscii) -> 1
            hasTrigger(tomorrowZh, tomorrowAscii) -> 2
            hasTrigger(yesterdayZh, yesterdayAscii) -> 3
            hasTrigger(timeZh, timeAscii) -> 4
            hasTrigger(weekdayZh, weekdayAscii) -> 5
            hasTrigger(yearZh, yearAscii) -> 6
            else -> return emptyList()
        }

        val c = if (calendar != null) (calendar.clone() as Calendar) else Calendar.getInstance()
        val out = ArrayList<EngineCandidate>(2)
        fun addDate(cal: Calendar, tag: String) {
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH) + 1
            val d = cal.get(Calendar.DAY_OF_MONTH)
            out.add(
                EngineCandidate(
                    display = "${y}年${m}月${d}日",
                    comment = tag,
                    source = EngineCandidate.SOURCE_SYNTHETIC_DIRECT
                )
            )
            out.add(
                EngineCandidate(
                    display = String.format(Locale.US, "%04d-%02d-%02d", y, m, d),
                    comment = "",
                    source = EngineCandidate.SOURCE_SYNTHETIC_DIRECT
                )
            )
        }

        when (kind) {
            1 -> addDate(c, "日期")
            2 -> {
                c.add(Calendar.DAY_OF_YEAR, 1)
                addDate(c, "明天")
            }
            3 -> {
                c.add(Calendar.DAY_OF_YEAR, -1)
                addDate(c, "昨天")
            }
            4 -> {
                val hh = c.get(Calendar.HOUR_OF_DAY)
                val mm = c.get(Calendar.MINUTE)
                out.add(
                    EngineCandidate(
                        display = String.format(Locale.US, "%02d:%02d", hh, mm),
                        comment = "时间",
                        source = EngineCandidate.SOURCE_SYNTHETIC_DIRECT
                    )
                )
            }
            5 -> {
                val dow = c.get(Calendar.DAY_OF_WEEK).coerceIn(1, 7)
                out.add(
                    EngineCandidate(
                        display = chineseWeekdays[dow],
                        comment = "星期",
                        source = EngineCandidate.SOURCE_SYNTHETIC_DIRECT
                    )
                )
            }
            6 -> {
                out.add(
                    EngineCandidate(
                        display = "${c.get(Calendar.YEAR)}年",
                        comment = "年份",
                        source = EngineCandidate.SOURCE_SYNTHETIC_DIRECT
                    )
                )
            }
        }
        return out
    }

    /**
     * Merges Rust engine candidates with offline Emoji & Date/Time suggestions while keeping every
     * engine candidate's original [engineIndex] intact.
     *
     * Fixes [CandidateEmojiMode]:
     * - [CandidateEmojiMode.Normal]: inserts up to 2 matched emojis right after rank 0 (visible immediately).
     * - [CandidateEmojiMode.Demoted]: inserts at most 1 matched emoji after top-3 Chinese candidates
     *   (visible in the strip without displacing top-3 choices or getting buried behind 60+ single chars).
     * - [CandidateEmojiMode.Off]: strips all emoji candidates.
     */
    fun augment(
        rawCandidates: List<EngineCandidate>,
        rawQuery: String,
        isComposing: Boolean,
        emojiMode: CandidateEmojiMode,
        enableDateTime: Boolean,
        isEmojiCandidate: (String) -> Boolean,
        isValidEmoji: (String) -> Boolean = { true },
        calendar: Calendar? = null
    ): List<ResolvedCandidate> {
        if (rawCandidates.isEmpty()) return emptyList()

        val base = ArrayList<ResolvedCandidate>(rawCandidates.size + 4)
        val existingEmojiFromDict = ArrayList<ResolvedCandidate>(2)
        val seenDisplays = HashSet<String>(rawCandidates.size + 4)

        for (i in rawCandidates.indices) {
            val c = rawCandidates[i]
            val hasEmoji = isEmojiCandidate(c.display)
            if (hasEmoji) {
                if (emojiMode == CandidateEmojiMode.Off) continue
                if (emojiMode == CandidateEmojiMode.Demoted) {
                    if (existingEmojiFromDict.isEmpty()) {
                        existingEmojiFromDict.add(ResolvedCandidate(i, c))
                    }
                    continue
                }
            }
            seenDisplays.add(c.display)
            base.add(ResolvedCandidate(i, c))
        }

        if (!isComposing) {
            // Predictions: re-insert single demoted dict emoji near slot 3 if any
            if (existingEmojiFromDict.isNotEmpty()) {
                val pos = minOf(3, base.size)
                base.addAll(pos, existingEmojiFromDict)
            }
            return base
        }

        val topDisplays = base.take(4).map { it.candidate.display }

        // 1. Dynamic Date/Time candidates (non-preemptive: placed right after rank 0)
        if (enableDateTime) {
            val dtItems = matchDateTime(topDisplays, rawQuery, calendar)
            if (dtItems.isNotEmpty()) {
                var insertAt = minOf(1, base.size)
                for (item in dtItems) {
                    if (seenDisplays.add(item.display)) {
                        base.add(insertAt, ResolvedCandidate(-1, item))
                        insertAt++
                    }
                }
            }
        }

        // 2. Semantic Emoji candidates (works across T9, 26-key, Shuangpin, and English)
        if (emojiMode != CandidateEmojiMode.Off) {
            val emojiLimit = if (emojiMode == CandidateEmojiMode.Normal) 2 else 1
            val matchedEmojis = OfflineEmojiCatalog.matchForCandidates(
                candidateDisplays = topDisplays,
                rawQuery = rawQuery,
                limit = emojiLimit,
                isValidEmoji = isValidEmoji
            )
            val toInsert = ArrayList<ResolvedCandidate>(emojiLimit)
            for (em in matchedEmojis) {
                if (seenDisplays.add(em)) {
                    toInsert.add(
                        ResolvedCandidate(
                            engineIndex = -1,
                            candidate = EngineCandidate(
                                display = em,
                                comment = "",
                                source = EngineCandidate.SOURCE_SYNTHETIC_DIRECT
                            )
                        )
                    )
                }
            }
            if (toInsert.isEmpty() && existingEmojiFromDict.isNotEmpty()) {
                toInsert.addAll(existingEmojiFromDict.take(emojiLimit))
            }
            if (toInsert.isNotEmpty()) {
                val insertAt = if (emojiMode == CandidateEmojiMode.Normal) {
                    minOf(1, base.size)
                } else {
                    // Demoted: after top-3 candidates so top choices stay untouched while emoji stays visible
                    minOf(3, base.size)
                }
                base.addAll(insertAt, toInsert)
            }
        }

        return base
    }
}
