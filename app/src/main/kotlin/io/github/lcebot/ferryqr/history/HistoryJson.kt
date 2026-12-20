package io.github.lcebot.ferryqr.history

import org.json.JSONArray
import org.json.JSONObject

/**
 * The one JSON form of history, which its file, an export and an import all take: an array of
 * entries, newest first, each holding its content, format and time, and of the rest only what the
 * user set on it.
 */
internal object HistoryJson {
    /** The entries [decode] could read, each content once, and whether it read every entry there. */
    class Decoded(val entries: List<HistoryEntry>, val whole: Boolean)

    /** [entries] as UTF-8 JSON. */
    fun encode(entries: List<HistoryEntry>): ByteArray {
        val array = JSONArray()
        entries.forEach {
            val o = JSONObject().put("text", it.text).put("format", it.format).put("time", it.time)
            if (it.favorite) o.put("favoritedAt", it.favoritedAt)
            if (it.shortcut) o.put("shortcut", true)
            if (it.favorite && it.favoriteRank != 0) o.put("favoriteRank", it.favoriteRank)
            it.label?.let { label -> o.put("label", label) }
            array.put(o)
        }
        return array.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * The entries in [bytes], an entry that cannot be read left out, or null when [bytes] hold no
     * array of entries at all.
     */
    fun decode(bytes: ByteArray): Decoded? {
        val array = try {
            JSONArray(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            return null
        }
        var whole = true
        val entries = (0 until array.length()).mapNotNull { i ->
            try {
                val o = array.getJSONObject(i)
                HistoryEntry(
                    text = checkNotNull(o.stringOrNull("text")),
                    format = o.stringOrNull("format").orEmpty(),
                    time = o.getLong("time"),
                    favoritedAt = o.optLong("favoritedAt"),
                    label = o.stringOrNull("label")?.ifEmpty { null },
                    // A shortcut may be marked by the time it was made one, which reads the same.
                    shortcut = o.optBoolean("shortcut") || o.optLong("shortcutAt") > 0L,
                    favoriteRank = o.optInt("favoriteRank"),
                )
            } catch (e: Exception) {
                whole = false
                null
            }
        }
            // Content is kept once, which the page keys its rows by, so a file holding some twice
            // keeps the first, the newest, rather than leaving the page unable to show it.
            .distinctBy { it.key }
        return Decoded(entries, whole)
    }

    /**
     * The string at [key], or null where it is missing or JSON null, which [JSONObject.optString]
     * would read as the text "null".
     */
    private fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else optString(key)
}
