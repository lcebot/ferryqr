package io.github.lcebot.ferryqr.content

internal object WifiParser {
    fun parse(text: String): WifiPayload? {
        val fields = Fields.pairs(text.substringAfter(':')).toMap()
        val ssid = fields["S"]?.let { quotedValue(it) }?.takeIf { it.isNotEmpty() } ?: return null
        val password = fields["P"]?.let { quotedValue(it) }?.takeIf { it.isNotEmpty() }
        val type = fields["T"]?.let { Fields.unescape(it) }?.trim()?.uppercase().orEmpty()
        val security = when {
            type.isEmpty() || type == "NOPASS" -> if (password == null) WifiSecurity.OPEN else WifiSecurity.WPA
            type == "WEP" -> WifiSecurity.WEP
            "EAP" in type -> WifiSecurity.EAP
            type == "SAE" || type == "WPA3" -> WifiSecurity.SAE
            else -> WifiSecurity.WPA
        }
        val hidden = fields["H"]?.let { Fields.unescape(it) }.equals("true", ignoreCase = true)
        return WifiPayload(text, ssid, password, security, hidden)
    }

    /**
     * A value as written, without the quotes the format allows around it. Only unescaped quotes are
     * the format's, so they are taken off before unescaping, and an escaped quote stays in the value.
     */
    private fun quotedValue(raw: String): String {
        val closingEscaped = raw.dropLast(1).takeLastWhile { it == '\\' }.length % 2 == 1
        val quoted = raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"') && !closingEscaped
        return Fields.unescape(if (quoted) raw.substring(1, raw.length - 1) else raw)
    }
}
