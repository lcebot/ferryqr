package io.github.lcebot.ferryqr.content

import kotlin.test.Test
import kotlin.test.assertEquals

/** The codes follow the WIFI: format as ZXing documents it, where quotes may wrap a value. */
class WifiParserTest {

    @Test
    fun takesOffTheFormatsQuotesButKeepsEscapedOnes() {
        assertEquals("pass", WifiParser.parse("WIFI:T:WPA;S:Home;P:\"pass\";;")!!.password)
        assertEquals("\"pass\"", WifiParser.parse("WIFI:T:WPA;S:Home;P:\\\"pass\\\";;")!!.password)
        assertEquals("Home \"5G\"", WifiParser.parse("WIFI:T:WPA;S:\"Home \\\"5G\\\"\";P:pass;;")!!.ssid)
    }
}
