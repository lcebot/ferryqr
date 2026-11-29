package io.github.lcebot.ferryqr.dispatch

import io.github.lcebot.ferryqr.content.Classifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/**
 * The forms come from each app's own scanner and links, so every one of them leads somewhere in
 * that app, and a vehicle's number reads as printed on it.
 */
class KnownLinksTest {

    private fun known(text: String) = KnownLink.of(Classifier.classify(text))

    /**
     * The app [text] belongs to, found by the same [ActiveFerries.claimant] read content goes
     * through, from the payload and link read here rather than through the content cache.
     */
    private fun claimant(text: String) = Classifier.classify(text).let { ActiveFerries.claimant(it, KnownLink.of(it)) }

    @Test
    fun weChatClaimsWhatItsScannerDispatches() {
        listOf(
            "weixin://qr/abc@qr",
            "weixin://wxpay/bizpayurl?pr=abc",
            "wxp://f2f0abc",
            "wxp://wbf2fabc",
            "wxhb://f2f0abc",
            "wedropf2fhb://abc",
            "https://wx.tenpay.com/f2f?t=abc",
            "https://payapp.wechatpay.cn/qr/abc",
            "https://payapp.wechatpay.cn/sjt/qr/abc",
            "https://weixin.qq.com/g/abc",
            "https://u.wechat.com/abc",
            "https://example.com/wechat/oauth2/authorize",
        ).forEach { assertEquals(ActiveFerries.WECHAT, claimant(it), it) }
        listOf("https://payapp.wechatpay.cn/other", "https://qr.alipay.com/abc").forEach {
            assertNotEquals(ActiveFerries.WECHAT, claimant(it), it)
        }
    }

    @Test
    fun eachAppClaimsItsOwnLinks() {
        assertEquals(ActiveFerries.ALIPAY, claimant("https://qr.alipay.com/fkx123"))
        assertEquals(ActiveFerries.ALIPAY, claimant("https://render.alipay.com/p/s/abc"))
        assertEquals(ActiveFerries.DIDI, claimant("https://z.didi.cn/htw?id=4E3D1B2A&p=2"))
        assertEquals(ActiveFerries.DIDI, claimant("https://dc.tt/anything"))
        assertEquals(ActiveFerries.MEITUAN, claimant("https://rms.meituan.com/dc/o/459136/2KKIfCBn7b9"))
        assertEquals(ActiveFerries.MEITUAN, claimant("https://m.dianping.com/shop/1"))
        assertEquals(ActiveFerries.MEITUAN, claimant("http://t8.pub/1145141919"))
        assertNull(claimant("https://example.com/"))
    }

    @Test
    fun meituanKeepsItsBikePrefixesExact() {
        assertNull(claimant("HTTP://T8.PUB/1145141919"))
        assertNull(claimant("https://meituan.com.example.com/"))
        assertNull(claimant("https://user@meituan.com/"))
    }

    @Test
    fun aWeChatSignInPathWinsOverTheHostItSitsOn() {
        assertEquals(ActiveFerries.WECHAT, claimant("https://i.meituan.com/wechat/oauth2/callback"))
    }

    @Test
    fun readsVehicleNumbers() {
        assertEquals(KnownLink.DIDI_BIKE, known("https://z.didi.cn/htw?id=4E3D1B2A&p=2"))
        assertEquals("1312627498", KnownLink.DIDI_BIKE.number(Classifier.classify("https://z.didi.cn/htw?id=4E3D1B2A&p=2")))
        assertEquals("12345678", KnownLink.DIDI_EBIKE.number(Classifier.classify("https://dc.tt/hm?vehicleId=12345678&type=code")))
        assertEquals("1145141919", KnownLink.MEITUAN_BIKE_DOWNLOAD.number(Classifier.classify("http://www.mobike.com/download/app.html?b=1145141919_1")))
        assertEquals(KnownLink.MEITUAN_EBIKE_D, known("http://t8.pub/D1234567"))
        assertEquals("D1234567", KnownLink.MEITUAN_EBIKE_D.number(Classifier.classify("http://t8.pub/D1234567")))
        assertEquals(KnownLink.MEITUAN_EBIKE, known("http://t9.pub/8661234"))
        assertEquals(KnownLink.MEITUAN_BIKE, known("http://t8.pub/1145141919"))
    }

    @Test
    fun namesWithoutAnOwnerStayUnclaimed() {
        assertEquals(KnownLink.BLUEGOGO_BIKE, known("https://www.bluegogo.com/qrcode.html?no=123456"))
        assertNull(claimant("https://www.bluegogo.com/qrcode.html?no=123456"))
    }

    @Test
    fun xiaomiLinksBelongToTheirApps() {
        assertEquals(KnownLink.MI_HOME_DEVICE, known("https://home.mi.com/do/home.html?f=xz&model=a"))
        assertEquals(ActiveFerries.MI_HOME, claimant("https://home.mi.com/do/home.html?f=xz&model=a"))
        assertEquals(KnownLink.XIAOMI_LOGIN, known("https://c3.account.xiaomi.com/longPolling/login?ticket=1"))
        assertEquals(ActiveFerries.XIAOMI_ACCOUNT, claimant("https://c3.account.xiaomi.com/longPolling/login?ticket=1"))
        assertNull(known("https://home.mi.com/do/home.html?f=other"))
    }

    @Test
    fun xiaomiSignInTakesItsRegionalHosts() {
        assertEquals(KnownLink.XIAOMI_LOGIN, known("https://sgp.account.xiaomi.com/longPolling/login?ticket=1"))
        assertEquals(ActiveFerries.XIAOMI_ACCOUNT, claimant("https://sgp.account.xiaomi.com/longPolling/login?ticket=1"))
    }

    @Test
    fun aHostOtherParsersMayReadOtherwiseBelongsToNoApp() {
        listOf(
            "https://qr.alipay.com\\@evil.example/",
            "https://u.wechat.com\\@evil.example/abc",
            "http://t8.pub\\@evil.example/1145141919",
            "https://z.didi.cn\\@evil.example/htw?id=4E3D1B2A",
            "https:\\\\qr.alipay.com/abc",
            "https://%71r.alipay.com/abc",
            "https://evil.example\\/wechat/oauth2/authorize",
        ).forEach {
            assertNull(known(it), it)
            assertNull(claimant(it), it)
        }
    }

    @Test
    fun xiaomiLinksNeedOnlyTheirPathAsPrinted() {
        assertEquals(KnownLink.XIAOMI_LOGIN, known("HTTPS://SGP.ACCOUNT.XIAOMI.COM/longPolling/login?ticket=1"))
        assertNull(known("https://sgp.account.xiaomi.com/LONGPOLLING/login?ticket=1"))
    }

    @Test
    fun xiaomiSignInRejectsAnyOtherRealHost() {
        listOf(
            "https://evil.example?.account.xiaomi.com/longPolling/login?x=1",
            "https://a@evil.example#.account.xiaomi.com/longPolling/login?x",
            "https://c3.account.xiaomi.com@evil.example/longPolling/login?x=1",
            "https://evil.example\\.account.xiaomi.com/longPolling/login?x=1",
            "https://account.xiaomi.com.evil.example/longPolling/login?x=1",
        ).forEach {
            assertNull(known(it), it)
            assertNull(claimant(it), it)
        }
    }
}
