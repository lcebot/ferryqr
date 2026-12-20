package io.github.lcebot.ferryqr.dispatch

import androidx.annotation.StringRes
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.content.Payload
import io.github.lcebot.ferryqr.content.SchemePayload
import io.github.lcebot.ferryqr.content.WebPayload
import io.github.lcebot.ferryqr.content.WebUrl
import io.github.lcebot.ferryqr.openin.OpenInApps

private const val ALIPAY = Alipay.PACKAGE

/** How a vehicle's number is read from the first group of a link's pattern. */
internal enum class Numbering { NONE, AS_PRINTED, HEX }

/**
 * Every form of link FerryQR knows, in one place: which app it belongs to, if any, which only that
 * app's own scanner opens properly, and what it is called. The first entry that matches decides,
 * so a specific form comes before the host it shares. An entry without an [owner] is only named.
 *
 * Web links are matched by the host [WebUrl] reads, as the browser opens them, so no pattern says
 * where a host ends; each pattern only reads what follows the host, or for an app's own scheme,
 * what follows the colon. Apps are handed the link as [WebPayload.handoff] gives it, so the app
 * reads the same host.
 */
internal enum class KnownLink(
    private val forms: List<LinkForm>,
    val owner: String?,
    @StringRes val title: Int,
    val numbering: Numbering = Numbering.NONE,
) {
    // Alipay: payment and collection codes on qr, which print personal and merchant codes alike,
    // the short links its mini programs share on ur, campaign pages such as red packet codes on
    // render, and the scanner landing page on ds.
    ALIPAY_CODE(web(WEB, hosts("qr.alipay.com")), ALIPAY, R.string.title_alipay_code),
    ALIPAY_MINI_PROGRAM(web(WEB, hosts("ur.alipay.com")), ALIPAY, R.string.title_alipay_mini_program),
    ALIPAY_CAMPAIGN(web(WEB, hosts("render.alipay.com"), "/p/.*"), ALIPAY, R.string.title_alipay_campaign),
    ALIPAY_PAGE(web(WEB, hosts("ds.alipay.com")), ALIPAY, R.string.app_alipay),

    // WeChat, by the forms its own scanner dispatches on and the hosts it resolves through its servers.
    WECHAT_PAY_CODE(
        app("wxp") + web(HTTPS, hosts("wx.tenpay.com"), "/f2f.*") + web(HTTPS, hosts("payapp.wechatpay.cn"), "/qr/.*"),
        OpenInApps.WECHAT, R.string.title_wechat_pay_code,
    ),
    WECHAT_MERCHANT_CODE(
        web(HTTPS, hosts("payapp.wechatpay.cn"), "/sjt/qr/.*") + web(HTTPS, hosts("wxpay.wxutil.com"), "/mch/pay/.*"),
        OpenInApps.WECHAT, R.string.title_wechat_merchant_code,
    ),
    WECHAT_PAY_COMPUTER(app("weixin", rest = "//wxpay/pcpayurl.*"), OpenInApps.WECHAT, R.string.title_wechat_pay_computer),
    WECHAT_PAY(app("weixin", rest = "//wxpay/.*") + web(HTTPS, hosts("payapp.weixin.qq.com")), OpenInApps.WECHAT, R.string.title_wechat_pay),
    WECHAT_RED_PACKET(app("wxhb", "wedropf2fhb", rest = "//.*"), OpenInApps.WECHAT, R.string.title_wechat_red_packet),
    WECHAT_CONTACT(web(WEB, hosts("u.wechat.com")) + app("weixin", rest = "//qr/.*"), OpenInApps.WECHAT, R.string.title_wechat_contact),
    WECHAT_GROUP(web(WEB, hosts("weixin.qq.com"), "/g/.*"), OpenInApps.WECHAT, R.string.title_wechat_group),
    WECHAT_WEB_LOGIN(web(HTTPS, hosts("login.weixin.qq.com"), "/l/.*"), OpenInApps.WECHAT, R.string.title_wechat_web_login),
    WECHAT_SIGN_IN(web(HTTPS, hosts("open.weixin.qq.com"), "/connect/confirm.*"), OpenInApps.WECHAT, R.string.title_wechat_sign_in),
    // Sign-in pages of other sites carry WeChat's sign-in path somewhere after the host. A link with
    // a user name before its host, or one whose host another parser may read otherwise, is not one
    // of them, as it fits no web form.
    WECHAT_OAUTH(carrying("wechat/oauth2"), OpenInApps.WECHAT, R.string.title_wechat_sign_in),
    // A mini program code that carries a plain link.
    WECHAT_MINI_PROGRAM(web(WEB, hosts("mp.weixin.qq.com"), "/a/.*"), OpenInApps.WECHAT, R.string.title_wechat_mini_program),
    WECHAT_OTHER(app("weixin", rest = "//.*") + web(WEB, hosts("weixin.qq.com")), OpenInApps.WECHAT, R.string.app_wechat),

    // DiDi prints a bike's decimal number in its link as hexadecimal; its e-bikes carry theirs as is.
    DIDI_BIKE(
        web(WEB, hosts(*DIDI_HOSTS), "/htw\\?(?:.*&)?id=([0-9a-f]{1,15})(?:&.*)?"),
        OpenInApps.DIDI, R.string.title_didi_bike, Numbering.HEX,
    ),
    DIDI_EBIKE(web(WEB, hosts(*DIDI_HOSTS), "/hm\\?(?:.*&)?vehicleId=(\\w+).*"), OpenInApps.DIDI, R.string.title_didi_ebike, Numbering.AS_PRINTED),
    DIDI_OTHER(web(WEB, hosts(*DIDI_HOSTS)), OpenInApps.DIDI, R.string.app_didi),
    BLUEGOGO_BIKE(web(WEB, hosts("www.bluegogo.com"), "/qrcode\\.html\\?(?:.*&)?no=(\\w+).*"), null, R.string.title_bluegogo_bike, Numbering.AS_PRINTED),

    // Meituan's bikes, which its scanner recognises by exact prefix: t9 and a D on t8 mark electric ones.
    MEITUAN_BIKE_DOWNLOAD(
        web(HTTP, hosts("www.mobike.com"), "/download/app\\.html\\?b=([^_&#]+).*", exact = true),
        OpenInApps.MEITUAN, R.string.title_meituan_bike, Numbering.AS_PRINTED,
    ),
    MEITUAN_EBIKE_D(web(HTTP, hosts("t8.pub"), "/(D\\w+).*", exact = true), OpenInApps.MEITUAN, R.string.title_meituan_ebike, Numbering.AS_PRINTED),
    MEITUAN_EBIKE(web(HTTP, hosts("t9.pub"), "/(\\w+).*", exact = true), OpenInApps.MEITUAN, R.string.title_meituan_ebike, Numbering.AS_PRINTED),
    MEITUAN_BIKE(web(HTTP, hosts("t8.pub"), "/(\\w+).*", exact = true), OpenInApps.MEITUAN, R.string.title_meituan_bike, Numbering.AS_PRINTED),
    MEITUAN_BIKE_LINK(web(HTTP, hosts("t8.pub", "t9.pub"), exact = true), OpenInApps.MEITUAN, R.string.app_meituan),
    // Meituan, Dianping, Maoyan and Mobike, among the domains Meituan's scan screen trusts, such as
    // ordering links on rms.meituan.com. Meituan opens any other link in its pages too, but it is no
    // more Meituan's than the browser's.
    DIANPING(web(WEB, domains("dianping.com", "dpurl.cn")), OpenInApps.MEITUAN, R.string.title_dianping),
    MAOYAN(web(WEB, domains("maoyan.com")), OpenInApps.MEITUAN, R.string.title_maoyan),
    MEITUAN_OTHER(web(WEB, domains("meituan.com", "meituan.net", "mobike.com")), OpenInApps.MEITUAN, R.string.app_meituan),

    // Xiaomi apps reached through private intents that no generic link resolution can find. Sign-in
    // codes come from the regional hosts of Xiaomi's account service, such as c3 or sgp, and every
    // host under account.xiaomi.com is Xiaomi's own, so any of them is taken rather than a list of
    // the regions known. The apps are handed the link as it opens, so only what follows the host has
    // to be written as they print it.
    XIAOMI_LOGIN(
        web(HTTPS, under("account.xiaomi.com"), "/longPolling/login\\?.*", caseSensitive = true),
        Xiaomi.ACCOUNT, R.string.title_xiaomi_login,
    ),
    MI_HOME_DEVICE(
        web(HTTPS, hosts("home.mi.com"), "/do/home\\.html\\?(?:f=xz|f=fnetsuoiea|a=).*", caseSensitive = true),
        Xiaomi.MI_HOME, R.string.title_mi_home_device,
    ),
    ;

    /** How [payload] matches this entry, or null when it does not. */
    private fun match(payload: Payload): MatchResult? = forms.firstNotNullOfOrNull { it.match(payload) }

    /** The number printed on the vehicle [payload] is the code of, for a vehicle's link. */
    fun number(payload: Payload): String? {
        val group = match(payload)?.groupValues?.getOrNull(1) ?: return null
        return when (numbering) {
            Numbering.NONE -> null
            Numbering.AS_PRINTED -> group
            Numbering.HEX -> group.toLongOrNull(16)?.toString()
        }
    }

    companion object {
        /**
         * The form [payload] has, or null for content FerryQR does not know. Read content holds it
         * as [ReadContent.knownLink], which every layer reads.
         */
        fun of(payload: Payload): KnownLink? = entries.firstOrNull { it.match(payload) != null }
    }
}

/** One form a [KnownLink] takes. */
internal sealed interface LinkForm {
    /** How [payload] matches this form, or null when it does not. */
    fun match(payload: Payload): MatchResult?
}

/**
 * Web links with one of [schemes] on [hosts] whose [tail][WebUrl.tail] matches [rest]. An [exact]
 * form, one its app's scanner recognises by its exact beginning, takes only a link written with its
 * scheme and host just as it opens, since without the module the code is left to that scanner to
 * read again as printed.
 */
private class WebForm(val schemes: Set<String>, val hosts: Hosts, val rest: Regex, val exact: Boolean) : LinkForm {
    override fun match(payload: Payload): MatchResult? {
        val url = (payload as? WebPayload)?.link ?: return null
        // A user name before the host, or a host that another parser may read otherwise, is in no form
        // an app prints, and only serves to disguise the host.
        if (url.scheme !in schemes || url.userInfo || url.ambiguous || !hosts.accept(url) || exact && !url.exact) return null
        return rest.matchEntire(url.tail)
    }
}

/** Links with one of [schemes], or with any when it is null, whose part after the colon matches [rest]. */
private class AppForm(val schemes: Set<String>?, val rest: Regex) : LinkForm {
    override fun match(payload: Payload): MatchResult? {
        val link = payload as? SchemePayload ?: return null
        if (schemes != null && link.scheme !in schemes) return null
        return rest.matchEntire(link.raw.substringAfter(':'))
    }
}

/**
 * The hosts a web form is on, those [takes] accepts, and whether such a link may name a port: the
 * forms an app prints name none, while a site's pages may.
 */
private class Hosts(private val takes: (String) -> Boolean, private val ports: Boolean) {
    fun accept(url: WebUrl): Boolean = takes(url.host) && (ports || url.port == null)
}

/** Exactly these hosts. */
private fun hosts(vararg names: String) = Hosts({ it in names }, ports = false)

/** These domains, each with every host under it, the suffix starting at a label. */
private fun domains(vararg names: String) = Hosts({ host -> names.any { host == it || host.endsWith(".$it") } }, ports = true)

/** The hosts under [name], not [name] itself. */
private fun under(name: String) = Hosts({ it.endsWith(".$name") }, ports = false)

private val ANY_HOST = Hosts({ true }, ports = true)

private val WEB = setOf("http", "https")
private val HTTPS = setOf("https")
private val HTTP = setOf("http")
private val DIDI_HOSTS = arrayOf("z.didi.cn", "dc.tt")

/**
 * [exact] keeps a form that its app's scanner recognises by exact prefix, case included, so its
 * pattern is matched case included too; [caseSensitive] alone does that for a form whose app reads
 * what follows the host case included.
 */
private fun web(
    schemes: Set<String>,
    hosts: Hosts,
    rest: String = ".*",
    exact: Boolean = false,
    caseSensitive: Boolean = exact,
): List<LinkForm> = listOf(WebForm(schemes, hosts, pattern(rest, caseSensitive), exact))

private fun app(vararg schemes: String, rest: String = ".*"): List<LinkForm> =
    listOf(AppForm(schemes.toSet(), pattern(rest, caseSensitive = false)))

/** Links of any scheme on any host that carry [text], case included, past the scheme and host. */
private fun carrying(text: String): List<LinkForm> {
    val rest = pattern(".*${Regex.escape(text)}.*", caseSensitive = true)
    return listOf(WebForm(WEB, ANY_HOST, rest, exact = false), AppForm(null, rest))
}

private fun pattern(rest: String, caseSensitive: Boolean): Regex = Regex(
    rest,
    if (caseSensitive) setOf(RegexOption.DOT_MATCHES_ALL) else setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
