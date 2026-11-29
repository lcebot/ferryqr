package io.github.lcebot.ferryqr.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BreakAnywhereTest {
    /** [text] as [breakAnywhere] gives it, with each zero-width space shown as a bar. */
    private fun marked(text: String): String? = breakAnywhere(text)?.replace('​', '|')

    @Test
    fun aPlainLinkBreaksBetweenEveryTwoCharacters() {
        assertEquals("h|t|t|p|s|:|/|/|a|.|b|/|x|?|y|=|1", marked("https://a.b/x?y=1"))
    }

    @Test
    fun chineseInALinkIsLeftToTheLineBreaker() {
        // Breaks only between the ASCII characters, never beside a Han one.
        assertEquals("a|b|/中文/|c|d", marked("ab/中文/cd"))
    }

    @Test
    fun thaiIsLeftToTheLineBreaker() {
        assertNull(marked("สวัสดีครับ"))
    }

    @Test
    fun kanaOnlyJapaneseIsLeftToTheLineBreaker() {
        assertNull(marked("ちょっとカード"))
    }

    @Test
    fun latinWithDiacriticsBreaksBetweenWholeCharacters() {
        // One accent precomposed and one combining, which stays with its letter.
        assertEquals("C|a|f|é|-|n|é|e", marked("Café-née"))
    }

    @Test
    fun textWithSpacesIsLeftAlone() {
        assertNull(marked("two words"))
    }
}
