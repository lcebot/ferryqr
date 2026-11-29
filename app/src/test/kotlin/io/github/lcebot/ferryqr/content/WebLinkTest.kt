package io.github.lcebot.ferryqr.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A web link is read as browsers read http and https links, so the host a card shows and warns about
 * is the one the link opens, and the link handed on is the one shown.
 */
class WebLinkTest {

    private fun link(text: String): WebUrl = assertIs<WebPayload>(Classifier.classify(text)).link

    @Test
    fun aBackslashEndsTheHost() {
        val link = link("https://evil.example\\@bank.com/login")
        assertEquals("evil.example", link.host)
        assertEquals("https://evil.example/@bank.com/login", link.url)
    }

    @Test
    fun userInfoEndsAtTheLastAt() {
        val link = link("https://x@bank.com@1.2.3.4/")
        assertEquals("1.2.3.4", link.host)
        assertTrue(link.ip)
        assertTrue(link.userInfo)
        assertEquals("https://1.2.3.4/", link.url)
    }

    @Test
    fun anAddressWrittenAsOneNumberIsAnAddress() {
        val link = link("http://3232235777/")
        assertEquals("192.168.1.1", link.host)
        assertTrue(link.ip)
    }

    @Test
    fun aPlainLinkIsReadAsWritten() {
        val link = link("https://Example.com:443/a?b=1#c")
        assertEquals("example.com", link.host)
        assertEquals(null, link.port)
        assertEquals("https://example.com/a?b=1#c", link.url)
        assertFalse(link.ip)
        assertFalse(link.exact)
        assertTrue(link("example.com/a").exact)
    }
}
