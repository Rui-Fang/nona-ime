package online.rayf.nonaime.input.candidates

import online.rayf.nonaime.engine.EngineCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.GregorianCalendar

class DynamicCandidateProviderTest {

    private fun cand(text: String, source: Int = EngineCandidate.SOURCE_SENTENCE): EngineCandidate =
        EngineCandidate(display = text, comment = "", source = source)

    private fun isEmoji(s: String): Boolean = s.any { Character.isHighSurrogate(it) || it.code in 0x2600..0x27BF }

    @Test
    fun emojiDemotedPlacesSingleEmojiNearSlot3WithoutDisplacingTop3OrEngineIndices() {
        val raw = listOf(cand("开心"), cand("开新"), cand("凯旋"), cand("开"), cand("凯"))
        val augmented = DynamicCandidateProvider.augment(
            rawCandidates = raw,
            rawQuery = "kaixin",
            isComposing = true,
            emojiMode = CandidateEmojiMode.Demoted,
            enableDateTime = false,
            isEmojiCandidate = ::isEmoji
        )
        // Top 3 stay untouched with original indices 0, 1, 2
        assertEquals("开心", augmented[0].candidate.display)
        assertEquals(0, augmented[0].engineIndex)
        assertEquals("开新", augmented[1].candidate.display)
        assertEquals(1, augmented[1].engineIndex)
        assertEquals("凯旋", augmented[2].candidate.display)
        assertEquals(2, augmented[2].engineIndex)

        // Slot 3 has the single synthetic emoji visible in strip
        assertEquals("😊", augmented[3].candidate.display)
        assertEquals(-1, augmented[3].engineIndex)
        assertEquals(EngineCandidate.SOURCE_SYNTHETIC_DIRECT, augmented[3].candidate.source)

        // Following engine candidates keep their original engine indices 3, 4
        assertEquals("开", augmented[4].candidate.display)
        assertEquals(3, augmented[4].engineIndex)
        assertEquals("凯", augmented[5].candidate.display)
        assertEquals(4, augmented[5].engineIndex)
    }

    @Test
    fun emojiNormalPlacesEmojiAfterRank0AndOffSuppressesAllEmojis() {
        val raw = listOf(cand("开心"), cand("开新"), cand("😄"))
        val normal = DynamicCandidateProvider.augment(
            rawCandidates = raw,
            rawQuery = "kaixin",
            isComposing = true,
            emojiMode = CandidateEmojiMode.Normal,
            enableDateTime = false,
            isEmojiCandidate = ::isEmoji
        )
        assertEquals("开心", normal[0].candidate.display)
        assertEquals(0, normal[0].engineIndex)
        assertEquals("😊", normal[1].candidate.display)
        assertEquals(-1, normal[1].engineIndex)

        val off = DynamicCandidateProvider.augment(
            rawCandidates = raw,
            rawQuery = "kaixin",
            isComposing = true,
            emojiMode = CandidateEmojiMode.Off,
            enableDateTime = false,
            isEmojiCandidate = ::isEmoji
        )
        assertFalse(off.any { isEmoji(it.candidate.display) })
        assertEquals(listOf("开心", "开新"), off.map { it.candidate.display })
    }

    @Test
    fun dynamicDateTimeGeneratesFormattedDatesTimesAndWeekdays() {
        // 2026-06-15 is Monday, 09:07
        val cal = GregorianCalendar(2026, Calendar.JUNE, 15, 9, 7, 0)

        val today = DynamicCandidateProvider.matchDateTime(listOf("今天"), "jintian", cal)
        assertEquals(listOf("2026年6月15日", "2026-06-15"), today.map { it.display })
        assertTrue(today.all { it.source == EngineCandidate.SOURCE_SYNTHETIC_DIRECT })

        val tomorrow = DynamicCandidateProvider.matchDateTime(listOf("明天"), "mingtian", cal)
        assertEquals(listOf("2026年6月16日", "2026-06-16"), tomorrow.map { it.display })

        val yesterday = DynamicCandidateProvider.matchDateTime(listOf("昨天"), "zuotian", cal)
        assertEquals(listOf("2026年6月14日", "2026-06-14"), yesterday.map { it.display })

        val time = DynamicCandidateProvider.matchDateTime(listOf("时间"), "shijian", cal)
        assertEquals(listOf("09:07"), time.map { it.display })

        val weekday = DynamicCandidateProvider.matchDateTime(listOf("星期"), "xingqi", cal)
        assertEquals(listOf("星期一"), weekday.map { it.display })
    }
}
