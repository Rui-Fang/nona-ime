package online.rayf.nonaime.input.candidates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineEmojiCatalogTest {

    @Test
    fun matchesChineseCandidatesAndSuffixPhrases() {
        val happy = OfflineEmojiCatalog.matchForCandidates(listOf("开心", "开心的"), rawQuery = "524946", limit = 2)
        assertTrue("Expected 😊 for 开心, got $happy", happy.contains("😊"))

        val coffee = OfflineEmojiCatalog.matchForCandidates(listOf("咖啡"), rawQuery = "52334", limit = 2)
        assertTrue("Expected ☕ for 咖啡, got $coffee", coffee.contains("☕"))

        // Suffix match for compound phrases like "太开心" -> "开心"
        val suffix = OfflineEmojiCatalog.matchForCandidates(listOf("太开心"), rawQuery = "taikaixin", limit = 1)
        assertTrue("Expected 😊 via suffix match, got $suffix", suffix.contains("😊"))
    }

    @Test
    fun matchesPinyinAndEnglishQueries() {
        val py = OfflineEmojiCatalog.matchForCandidates(listOf("其他"), rawQuery = "kafei", limit = 1)
        assertEquals(listOf("☕"), py)

        val en = OfflineEmojiCatalog.matchForCandidates(listOf("happy"), rawQuery = "happy", limit = 2)
        assertTrue("Expected 😊 for English 'happy', got $en", en.contains("😊"))
    }

    @Test
    fun respectsIsValidEmojiFilter() {
        val filtered = OfflineEmojiCatalog.matchForCandidates(
            candidateDisplays = listOf("开心"),
            rawQuery = "kaixin",
            limit = 2,
            isValidEmoji = { it != "😊" }
        )
        assertFalse(filtered.contains("😊"))
    }

    @Test
    fun offlineSearchSupportsChinesePinyinEnglishAndDecodedT9() {
        val byZh = OfflineEmojiCatalog.search("猫")
        assertTrue("Expected 🐱 for 中文 '猫', got $byZh", byZh.contains("🐱"))

        val byPyPrefix = OfflineEmojiCatalog.search("kaix")
        assertTrue("Expected 😊 for pinyin prefix 'kaix', got $byPyPrefix", byPyPrefix.contains("😊"))

        val byEn = OfflineEmojiCatalog.search("coffee")
        assertTrue("Expected ☕ for English 'coffee', got $byEn", byEn.contains("☕"))

        val byT9Decoded = OfflineEmojiCatalog.search("524946", decodedCandidates = listOf("开心"))
        assertTrue("Expected 😊 for T9 decoded '开心', got $byT9Decoded", byT9Decoded.contains("😊"))
    }
}
