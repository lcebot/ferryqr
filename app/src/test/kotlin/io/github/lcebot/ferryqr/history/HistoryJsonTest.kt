package io.github.lcebot.ferryqr.history

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryJsonTest {
    private fun decode(json: String) = HistoryJson.decode(json.toByteArray(Charsets.UTF_8))

    @Test
    fun entriesComeBackAsTheyWent() {
        val entries = listOf(
            HistoryEntry("https://example.com/ü", "QR_CODE", 300, favoritedAt = 250, label = "Name", shortcut = true, favoriteRank = 2),
            HistoryEntry("WIFI:S:home;;", "QR_CODE", 200, favoritedAt = 150),
            HistoryEntry("line one\nline \"two\"", "DATA_MATRIX", 100),
        )
        val decoded = assertNotNull(HistoryJson.decode(HistoryJson.encode(entries)))
        assertTrue(decoded.whole)
        assertEquals(entries, decoded.entries)
    }

    @Test
    fun aShortcutMarkedByItsTimeReadsAsOne() {
        val decoded = assertNotNull(decode("""[{"text":"a","format":"QR_CODE","time":1,"favoritedAt":1,"shortcutAt":5}]"""))
        assertTrue(decoded.entries.single().shortcut)
    }

    @Test
    fun anEntryThatCannotBeReadIsLeftOut() {
        val decoded = assertNotNull(decode("""[{"text":"a","format":"QR_CODE","time":1},{"format":"QR_CODE","time":2},3]"""))
        assertFalse(decoded.whole)
        assertEquals(listOf("a"), decoded.entries.map { it.text })
    }

    @Test
    fun contentHeldTwiceKeepsTheFirst() {
        val decoded = assertNotNull(decode("""[{"text":"a","format":"QR_CODE","time":2,"label":"new"},{"text":"a","format":"QR_CODE","time":1}]"""))
        assertTrue(decoded.whole)
        assertEquals("new", decoded.entries.single().label)
    }

    @Test
    fun whatIsNoArrayOfEntriesIsNoHistory() {
        assertNull(decode("""{"text":"a"}"""))
        assertNull(decode("not json"))
        assertNull(decode(""))
        assertEquals(emptyList<HistoryEntry>(), assertNotNull(decode("[]")).entries)
    }
}
