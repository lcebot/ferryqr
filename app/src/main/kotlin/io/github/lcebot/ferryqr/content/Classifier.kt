package io.github.lcebot.ferryqr.content

import io.github.lcebot.ferryqr.scan.MINI_PROGRAM_FORMAT
import java.io.ByteArrayOutputStream
import java.net.URLEncoder

object Classifier {

    /** GSMA activation code without the `LPA:` prefix: `1$SM-DP+ address$matching ID`. */
    private val ESIM_BARE = Regex("^1\\$[^$\\s]+\\$\\S*$")
    private val SCHEME = Regex("^([A-Za-z][A-Za-z0-9+.\\-]*):(.+)$", RegexOption.DOT_MATCHES_ALL)
    private val SMS_COLON = Regex("^sms:([^:?]+):(.*)$", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    /** What ends a web link's host and port, a backslash among them as browsers read http and https. */
    private const val AUTHORITY_END = "/?#\\"
    private const val FORBIDDEN_IN_HOST = " #%/:<>?@[\\]^|"
    private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443)
    private val BARE_WEB = Regex(
        "^(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}(?::\\d{1,5})?(?:[/?#]\\S*)?$"
    )
    private val WHITESPACE = Regex("\\s")

    /** Schemes that must never be handed to another app from untrusted input. */
    val BLOCKED_SCHEMES = setOf("file", "content", "javascript", "data", "about", "blob")

    /** [format] is the symbology the content came from, which settles it for mini program codes. */
    fun classify(raw: String, format: String = ""): Payload {
        if (format == MINI_PROGRAM_FORMAT) return MiniProgramPayload(raw)
        // Read before trimming: a boarding pass is fixed width, and its last field may be spaces.
        BoardingPassParser.parse(raw)?.let { return BoardingPassPayload(raw, it) }
        val text = raw.trim()
        fun has(prefix: String) = text.startsWith(prefix, ignoreCase = true)
        return when {
            text.isEmpty() -> TextPayload(raw)
            has("FIDO:/") -> FidoPayload(text)
            has("LPA:") || ESIM_BARE.matches(text) -> EsimPayload(text)
            has("WIFI:") -> WifiParser.parse(text) ?: TextPayload(text)
            has("DPP:") -> DppPayload(text)
            has("BEGIN:VCARD") -> ContactPayload(text, ContactParser.vCard(text))
            has("MECARD:") -> ContactPayload(text, ContactParser.meCard(text))
            has("BEGIN:VEVENT") || has("BEGIN:VCALENDAR") ->
                EventParser.parse(text)?.let { EventPayload(text, it) } ?: TextPayload(text)
            has("MATMSG:") -> mailto(text)
            // Read before the whitespace check: labels are often written with their spaces unescaped.
            has("otpauth://") -> OtpParser.parse(text)?.let { OtpPayload(text, it) } ?: uriLike(text)
            has("SMSTO:") -> smsto(text, text.substringAfter(':'))
            SMS_COLON.matches(text) -> smsto(text, text.substringAfter(':'))
            WHITESPACE.containsMatchIn(text) -> TextPayload(text)
            else -> uriLike(text)
        }
    }

    private fun uriLike(text: String): Payload {
        val match = SCHEME.matchEntire(text)
        if (match != null) {
            val scheme = match.groupValues[1].lowercase()
            // "example.com:8080/x" parses as scheme "example.com"; real dotted schemes use "://".
            if ('.' !in scheme || match.groupValues[2].startsWith("//")) {
                return when (scheme) {
                    "http", "https" -> web(text, text) ?: TextPayload(text)
                    in BLOCKED_SCHEMES -> TextPayload(text)
                    else -> SchemePayload(text, text, scheme)
                }
            }
        }
        val looksLikeSite = text.startsWith("www.", ignoreCase = true) || text.any { it == '/' || it == '?' }
        if (looksLikeSite && BARE_WEB.matches(text)) return web(text, "https://$text") ?: TextPayload(text)
        return TextPayload(text)
    }

    private fun web(raw: String, url: String): WebPayload? = webUrl(url)?.let { WebPayload(raw, it) }

    /**
     * The http or https link [link] read by the rules browsers follow for those schemes, so the host
     * a card shows is the one the link opens: slashes and backslashes after the scheme are skipped, a
     * backslash ends the host as a slash does, and user info ends at the last '@'. Null for a link a
     * browser would not open.
     */
    private fun webUrl(link: String): WebUrl? {
        val scheme = link.substringBefore(':').lowercase()
        var start = scheme.length + 1
        while (start < link.length && (link[start] == '/' || link[start] == '\\')) start++
        var end = start
        while (end < link.length && link[end] !in AUTHORITY_END) end++
        val authority = link.substring(start, end)
        val at = authority.lastIndexOf('@')
        val hostAndPort = authority.substring(at + 1)
        val ipv6 = hostAndPort.startsWith('[')
        val written: String
        val portText: String
        if (ipv6) {
            val close = hostAndPort.indexOf(']')
            if (close < 0) return null
            written = hostAndPort.substring(0, close + 1)
            val after = hostAndPort.substring(close + 1)
            if (after.isNotEmpty() && !after.startsWith(':')) return null
            portText = after.removePrefix(":")
        } else {
            written = hostAndPort.substringBefore(':')
            portText = hostAndPort.substringAfter(':', "")
        }
        val port = when {
            portText.isEmpty() -> null
            portText.all { it in '0'..'9' } -> portText.toIntOrNull()?.takeIf { it <= 0xFFFF } ?: return null
            else -> return null
        }?.takeUnless { it == DEFAULT_PORTS[scheme] }
        val host = if (ipv6) ipv6Address(written) else domain(written)
        if (host == null) return null
        val rest = link.substring(end)
        val beforeFragment = rest.substringBefore('#')
        val origin = "$scheme://$host" + port?.let { ":$it" }.orEmpty()
        return WebUrl(
            scheme = scheme,
            host = host,
            port = port,
            path = beforeFragment.substringBefore('?').replace('\\', '/').ifEmpty { "/" },
            query = if ('?' in beforeFragment) beforeFragment.substringAfter('?') else null,
            fragment = if ('#' in rest) rest.substringAfter('#') else null,
            ip = ipv6 || endsInNumber(host),
            userInfo = at >= 0,
            exact = link.substring(0, end) == origin && link.getOrNull(end) != '\\',
            ambiguous = link.substring(scheme.length + 1, start) != "//" || link.getOrNull(end) == '\\' ||
                !ipv6 && host != written.lowercase(),
        )
    }

    /** An IPv6 address in its brackets, in lower case; null for brackets around anything else. */
    private fun ipv6Address(written: String): String? =
        written.takeIf { it.length > 2 && it.substring(1, it.length - 1).all { c -> hexDigit(c) >= 0 || c == ':' || c == '.' } }
            ?.lowercase()

    /**
     * A host name with its percent escapes decoded and in lower case, and a host that ends in a
     * number read as the IPv4 address browsers take it for, such as 3232235777 for 192.168.1.1. Null
     * for a host that browsers reject.
     */
    private fun domain(written: String): String? {
        val host = percentDecoded(written).lowercase()
        if (host.isEmpty() || host.any { it in FORBIDDEN_IN_HOST || it.code < 0x20 || it.code == 0x7F }) return null
        return if (endsInNumber(host)) ipv4(host) else host
    }

    /** The labels of [host], without the empty one a trailing dot leaves. */
    private fun labels(host: String): List<String> =
        host.split('.').let { if (it.size > 1 && it.last().isEmpty()) it.dropLast(1) else it }

    /** Whether browsers read [host] as an IPv4 address, which they do when its last label is a number. */
    private fun endsInNumber(host: String): Boolean {
        val last = labels(host).last()
        return last.isNotEmpty() && last.all { it in '0'..'9' } || ipv4Number(last) != null
    }

    /**
     * [host] as an IPv4 address in dotted decimal. Browsers take up to four numbers, each decimal,
     * octal after a leading zero or hexadecimal after 0x, the last of them filling the bytes the
     * others leave. Null for numbers that make no address.
     */
    private fun ipv4(host: String): String? {
        val parts = labels(host)
        if (parts.size > 4) return null
        val numbers = parts.map { ipv4Number(it) ?: return null }
        if (numbers.dropLast(1).any { it > 255 } || numbers.last() >= 1L shl (8 * (5 - numbers.size))) return null
        var address = numbers.last()
        numbers.dropLast(1).forEachIndexed { i, n -> address += n shl (8 * (3 - i)) }
        return (3 downTo 0).joinToString(".") { ((address shr (8 * it)) and 0xFFL).toString() }
    }

    private fun ipv4Number(part: String): Long? {
        if (part.isEmpty()) return null
        val (digits, radix) = when {
            part.startsWith("0x", ignoreCase = true) -> part.substring(2) to 16
            part.length > 1 && part[0] == '0' -> part.substring(1) to 8
            else -> part to 10
        }
        if (digits.isEmpty()) return 0L
        // Too long for a Long is far beyond any address, so it fails as such a number does.
        return digits.takeIf { it.all { c -> hexDigit(c) in 0 until radix } }?.toLongOrNull(radix)
    }

    /** [text] with its percent escapes decoded as UTF-8; a '%' that starts no escape stays. */
    private fun percentDecoded(text: String): String {
        if ('%' !in text) return text
        val out = StringBuilder()
        val bytes = ByteArrayOutputStream()
        fun flush() {
            if (bytes.size() > 0) out.append(String(bytes.toByteArray(), Charsets.UTF_8))
            bytes.reset()
        }
        var i = 0
        while (i < text.length) {
            val high = hexDigit(text.getOrNull(i + 1))
            val low = hexDigit(text.getOrNull(i + 2))
            if (text[i] == '%' && high >= 0 && low >= 0) {
                bytes.write(high * 16 + low)
                i += 3
            } else {
                flush()
                out.append(text[i])
                i++
            }
        }
        flush()
        return out.toString()
    }

    /** The value of the ASCII hexadecimal digit [c], or -1 for anything else. */
    private fun hexDigit(c: Char?): Int {
        if (c == null) return -1
        return when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }
    }

    private fun mailto(text: String): Payload {
        val fields = Fields.pairs(text.substringAfter(':')).associate { (k, v) -> k to Fields.unescape(v).trim() }
        val to = fields["TO"].orEmpty()
        val query = listOfNotNull(
            fields["SUB"]?.takeIf { it.isNotEmpty() }?.let { "subject=${encode(it)}" },
            fields["BODY"]?.takeIf { it.isNotEmpty() }?.let { "body=${encode(it)}" },
        ).joinToString("&")
        val uri = "mailto:" + encode(to) + if (query.isEmpty()) "" else "?$query"
        return SchemePayload(text, uri, "mailto")
    }

    /**
     * `SMSTO:number:body`, the non-URI form most generators emit. A number that a `?` ends first is
     * the URI form, `smsto:number?body=text`, which is opened as written.
     */
    private fun smsto(text: String, rest: String): Payload {
        val end = rest.indexOfAny(charArrayOf(':', '?'))
        if (end >= 0 && rest[end] == '?') return uriLike(text)
        val number = (if (end < 0) rest else rest.substring(0, end)).trim()
        val body = if (end < 0) "" else rest.substring(end + 1).trim()
        if (number.isEmpty()) return TextPayload(text)
        val uri = "smsto:" + encode(number) + if (body.isEmpty()) "" else "?body=${encode(body)}"
        return SchemePayload(text, uri, "smsto")
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
