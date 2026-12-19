package io.github.lcebot.ferryqr.history

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HistoryMergeTest {
    private fun entry(
        text: String,
        time: Long,
        format: String = "QR_CODE",
        favoritedAt: Long = 0L,
        label: String? = null,
        shortcut: Boolean = false,
        favoriteRank: Int = 0,
    ) = HistoryEntry(text, format, time, favoritedAt, label, shortcut, favoriteRank)

    private fun List<HistoryEntry>.of(text: String) = single { it.text == text }

    @Test
    fun contentOnBothSidesTakesTheLaterScanAndItsFormat() {
        val local = listOf(entry("a", time = 100, format = "QR_CODE"), entry("b", time = 300, format = "QR_CODE"))
        val file = listOf(entry("a", time = 200, format = "AZTEC"), entry("b", time = 50, format = "DATA_MATRIX"))
        val merged = mergeHistory(local, file)
        assertEquals(200, merged.of("a").time)
        assertEquals("AZTEC", merged.of("a").format)
        assertEquals(300, merged.of("b").time)
        assertEquals("QR_CODE", merged.of("b").format)
        assertEquals(2, merged.size)
    }

    @Test
    fun whatTheUserSetHereWins() {
        val local = listOf(entry("a", time = 100, favoritedAt = 10, label = "Mine", shortcut = true, favoriteRank = 3))
        val file = listOf(entry("a", time = 200, favoritedAt = 20, label = "Theirs", favoriteRank = 0))
        val merged = mergeHistory(local, file).of("a")
        assertEquals("Mine", merged.label)
        assertEquals(10, merged.favoritedAt)
        assertEquals(3, merged.favoriteRank)
        assertTrue(merged.shortcut)
    }

    @Test
    fun whatIsMissingHereComesFromTheFile() {
        val local = listOf(entry("a", time = 100))
        val file = listOf(entry("a", time = 50, favoritedAt = 20, label = "Theirs"))
        val merged = mergeHistory(local, file).of("a")
        assertTrue(merged.favorite)
        assertEquals(20, merged.favoritedAt)
        assertEquals("Theirs", merged.label)
        assertEquals(100, merged.time)
    }

    @Test
    fun aFavoriteOnEitherSideStaysOne() {
        val local = listOf(entry("a", time = 100, favoritedAt = 10))
        val file = listOf(entry("a", time = 200))
        assertTrue(mergeHistory(local, file).of("a").favorite)
    }

    @Test
    fun shortcutsAreNeverTakenFromTheFile() {
        val local = listOf(entry("a", time = 100, favoritedAt = 10))
        val file = listOf(entry("a", time = 200, favoritedAt = 20, shortcut = true), entry("b", time = 300, favoritedAt = 30, shortcut = true))
        val merged = mergeHistory(local, file)
        assertFalse(merged.of("a").shortcut)
        assertFalse(merged.of("b").shortcut)
    }

    @Test
    fun theFileKeepsTheFirstOfContentItHoldsTwice() {
        val file = listOf(entry("a", time = 200, label = "First"), entry("a", time = 300, label = "Second"))
        val merged = mergeHistory(emptyList(), file)
        assertEquals(1, merged.size)
        assertEquals("First", merged.single().label)
    }

    @Test
    fun favoritesFromTheFileComeAfterEveryLocalFavoriteInTheFileOrder() {
        val local = listOf(
            entry("x", time = 500, favoritedAt = 50, favoriteRank = 0),
            entry("y", time = 400, favoritedAt = 40, favoriteRank = 2),
            entry("c", time = 100),
        )
        // In the file's own order, by rank and then the newest favorite first: c, d, then e.
        val file = listOf(
            entry("e", time = 900, favoritedAt = 90, favoriteRank = 1),
            entry("d", time = 800, favoritedAt = 70, favoriteRank = 0),
            entry("c", time = 700, favoritedAt = 80, favoriteRank = 0),
            entry("x", time = 600, favoritedAt = 60, favoriteRank = 5),
        )
        val merged = mergeHistory(local, file)
        assertEquals(listOf("x", "y", "c", "d", "e"), HistoryStore.favoritesOf(merged).map { it.text })
        // A local favorite keeps the rank it has here.
        assertEquals(0, merged.of("x").favoriteRank)
        assertEquals(2, merged.of("y").favoriteRank)
    }

    @Test
    fun favoritesFromTheFileKeepTheirOrderWithNoneHere() {
        val file = listOf(
            entry("a", time = 300, favoritedAt = 10, favoriteRank = 1),
            entry("b", time = 200, favoritedAt = 20, favoriteRank = 0),
        )
        assertEquals(listOf("b", "a"), HistoryStore.favoritesOf(mergeHistory(emptyList(), file)).map { it.text })
    }

    @Test
    fun theResultIsNewestFirst() {
        val local = listOf(entry("b", time = 300), entry("d", time = 100))
        val file = listOf(entry("a", time = 400), entry("c", time = 200), entry("d", time = 500))
        assertEquals(listOf("d", "a", "b", "c"), mergeHistory(local, file).map { it.text })
    }

    @Test
    fun entriesOnlyInTheFileComeAsTheyAre() {
        val added = mergeHistory(emptyList(), listOf(entry("a", time = 100, format = "AZTEC", label = "Name"))).single()
        assertEquals("AZTEC", added.format)
        assertEquals("Name", added.label)
    }
}
