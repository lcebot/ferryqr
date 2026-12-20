package io.github.lcebot.ferryqr.history

import android.content.Context
import android.util.AtomicFile
import io.github.lcebot.ferryqr.AppSettings
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.dispatch.ReadContent
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Entries other than favorites beyond this many are dropped, oldest first. */
private const val MAX_ENTRIES = 512

// Far above what a full history takes, so a large file picked by mistake is turned down before
// it fills the memory.
private const val MAX_IMPORT_BYTES = 16 shl 20

/**
 * [favoritedAt] is when the entry became a favorite, or 0 while it is not one. [label] is a name the
 * user gave the entry, shown in place of its content. [shortcut] tells whether the user added the
 * favorite to the app shortcuts, which follow the order of the favorites. [favoriteRank] places a
 * favorite among the others, lowest first; favorites of the same rank, as all are until the user
 * reorders them, show the newest first.
 */
data class HistoryEntry(
    val text: String,
    val format: String,
    val time: Long,
    val favoritedAt: Long = 0L,
    val label: String? = null,
    val shortcut: Boolean = false,
    val favoriteRank: Int = 0,
) {
    val favorite: Boolean get() = favoritedAt > 0L

    /** What makes two entries the same code, see [historyKey]. */
    val key: String get() = historyKey(text)

    /** What the entry holds, read once for every place that shows, names or opens it. */
    val content: ReadContent get() = ReadContent.of(text, format)
}

/**
 * What makes content the same code in history, from its [text]: history keeps one entry per content,
 * whatever format it was read in, so a code scanned again, or the same code found in an imported
 * file, is the entry already there.
 */
internal fun historyKey(text: String): String = text

/** Marks what is kept of an entry outside the app: its content itself, or only a digest of it. */
private const val SAVED_TEXT = "text:"
private const val SAVED_DIGEST = "sha256:"

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/**
 * The SHA-256 digest of [text], in hexadecimal. Looking up each half byte keeps it cheap, since
 * finding a saved entry may hash much of the history.
 */
internal fun digestOf(text: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    val hex = CharArray(bytes.size * 2)
    bytes.forEachIndexed { index, byte ->
        val value = byte.toInt() and 0xff
        hex[index * 2] = HEX_DIGITS[value ushr 4]
        hex[index * 2 + 1] = HEX_DIGITS[value and 0x0f]
    }
    return String(hex)
}

/**
 * What is kept of [content] where the system holds it outside the app, as saved state while the
 * process is gone and app shortcuts are: the content itself, unless it is of a sensitive kind, such
 * as a two-factor key, that [settings] do not keep in history, when only a digest goes there. Either
 * finds the entry again through [HistoryStore.findSaved] once the history is read.
 */
fun savedForm(content: ReadContent, settings: AppSettings): String {
    val kind = content.sensitiveKind
    return if (kind == null || settings.keeps(kind).value) SAVED_TEXT + content.text else SAVED_DIGEST + digestOf(content.text)
}

/**
 * Whether [entry] is the one kept as [saved], a [savedForm]. Only sensitive kinds are kept as a
 * digest, so an entry of any other kind is passed over without hashing it.
 */
private fun isSaved(entry: HistoryEntry, saved: String): Boolean = when {
    saved.startsWith(SAVED_TEXT) -> entry.key == saved.removePrefix(SAVED_TEXT)
    saved.startsWith(SAVED_DIGEST) ->
        entry.content.sensitiveKind != null && digestOf(entry.text) == saved.removePrefix(SAVED_DIGEST)
    else -> false
}

/** What asking to make content a favorite, or to stop it being one, came to. */
sealed interface FavoriteRequest {
    /** The change is made. */
    data object Done : FavoriteRequest

    /** Nothing has changed yet: the content becomes a favorite once named, the name starting from [initialName]. */
    data class NeedsName(val initialName: String) : FavoriteRequest
}

/** A history file read for importing, which changes nothing until [HistoryStore.import] takes it in. */
sealed interface ImportFile {
    /** The file holds no history that can be read. */
    data object Unreadable : ImportFile

    /** The file is history, but holds no entry this history takes. */
    data object Empty : ImportFile

    /** The file holds [entries] this history takes, each content once, see [HistoryStore.readImport]. */
    class Ready(val entries: List<HistoryEntry>) : ImportFile
}

/**
 * An import done: [count] entries of the file are in the history it left, [after]; [before] is the
 * history as it was until then.
 */
class HistoryImport(val before: List<HistoryEntry>, val after: List<HistoryEntry>, val count: Int)

/**
 * Scan history kept in a single JSON file in app-private storage. Newest entries come first, and
 * scanning the same content again moves it to the top instead of adding a duplicate, keeping what
 * the user set on it. Favorites survive both the size limit and clearing the history.
 *
 * Every change applies at once, in the order it was made, on the thread that made it, so the next
 * frame already shows it; the file is written afterwards, one write at a time, each with the latest
 * entries. Changes made while the file is still being read wait for it and then apply in order.
 */
class HistoryStore private constructor(private val context: Context) {

    private val file = AtomicFile(File(context.filesDir, "history.json"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Orders the changes to [_entries] and to [pending], so each applies to the one before it. */
    private val lock = Any()

    /** Changes made before the file was read, applied once it is. Guarded by [lock]. */
    private val pending = ArrayList<(List<HistoryEntry>) -> List<HistoryEntry>>()

    /** Asks the writer to save the latest entries; requests made while it writes merge into one. */
    private val saves = Channel<Unit>(Channel.CONFLATED)

    private val _entries = MutableStateFlow<List<HistoryEntry>?>(null)

    /** The entries, newest first, or null while the file is still being read. */
    val entries: StateFlow<List<HistoryEntry>?> = _entries.asStateFlow()

    /**
     * The history file as it was when it could not be read in full, kept aside so it can still be
     * exported for recovering what it held, until it is exported or let go. Saving goes on with the
     * entries that could be read, so the app keeps working meanwhile. No other copy of history is
     * kept, since one among the app's own files would be out of reach without root, so exporting is
     * how what history holds leaves the app.
     */
    private val unreadable = File(context.filesDir, "history.unreadable.json")

    private val _damaged = MutableStateFlow(false)

    /** Whether a history file that could not be read in full waits to be exported or let go. */
    val damaged: StateFlow<Boolean> = _damaged.asStateFlow()

    init {
        scope.launch {
            val read = runCatching { read() }.getOrElse { FileRead(emptyList(), writable = false) }
            _damaged.value = unreadable.exists()
            synchronized(lock) {
                var current = withinLimits(emptyList(), read.entries)
                pending.forEach { current = withinLimits(current, it(current)) }
                pending.clear()
                _entries.value = current
                if (current != read.entries) {
                    val _ = saves.trySend(Unit)
                }
            }
            // A file that could neither be read nor set aside holds the only copy of the history, so
            // for the rest of the process nothing is written over it, and the shortcuts stay as they
            // were with it. The entries still change in memory, so the app keeps working meanwhile.
            if (!read.writable) return@launch
            scope.launch { ShortcutSync(context, entries).run() }
            // The entries last written, so a request that finds them unchanged writes nothing.
            var written: List<HistoryEntry>? = null
            for (request in saves) {
                val snapshot = _entries.value ?: continue
                if (snapshot === written) continue
                written = snapshot
                // One failed write leaves the next to try again, rather than ending saving for good.
                try {
                    save(snapshot)
                } catch (e: Exception) {
                    // The entries stay in memory, and the next change writes them all again.
                }
            }
        }
    }

    /** Writes the history file that could not be read to [out], as it was; false when that fails. */
    fun exportDamaged(out: OutputStream): Boolean = runCatching {
        unreadable.inputStream().use { it.copyTo(out) }
    }.isSuccess

    /** Lets go of the history file that could not be read, once exported or no longer wanted. */
    fun forgetDamaged() {
        scope.launch {
            unreadable.delete()
            _damaged.value = false
        }
    }

    /** Writes the history to [out] once the file is read, in the form its file takes; false when that fails. */
    suspend fun export(out: OutputStream): Boolean {
        val all = entries.filterNotNull().first()
        return withContext(Dispatchers.IO) { runCatching { out.write(HistoryJson.encode(all)) }.isSuccess }
    }

    /**
     * Reads the history [input] holds for importing and closes it, which changes nothing yet.
     * Entries other than favorites of a sensitive kind the settings do not keep are left out, as
     * [record] leaves them out, and a name that is no name of the user's own is dropped, as
     * [rename] drops it; telling either classifies every entry, so it runs off the main thread.
     */
    suspend fun readImport(input: InputStream): ImportFile {
        val decoded = withContext(Dispatchers.IO) {
            input.use { runCatching { readLimited(it)?.let(HistoryJson::decode) }.getOrNull() }
        } ?: return ImportFile.Unreadable
        val settings = AppSettings.of(context)
        val taken = withContext(Dispatchers.Default) {
            decoded.entries.mapNotNull { entry ->
                val kind = if (entry.favorite) null else entry.content.sensitiveKind
                if (kind != null && !settings.keeps(kind).value) return@mapNotNull null
                val label = entry.label ?: return@mapNotNull entry
                entry.copy(label = ownLabel(entry.content, label))
            }
        }
        return if (taken.isEmpty()) ImportFile.Empty else ImportFile.Ready(taken)
    }

    private fun readLimited(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            out.write(buffer, 0, read)
            if (out.size() > MAX_IMPORT_BYTES) return null
        }
    }

    /**
     * Takes in the entries of [file] once the history is read, merged into this one, see
     * [mergeHistory], or with [replace] in its place, favorites and shortcuts included, in one change.
     */
    suspend fun import(file: ImportFile.Ready, replace: Boolean): HistoryImport {
        val _ = entries.filterNotNull().first()
        val taken = file.entries
        val done = update<HistoryImport?>(
            unread = null,
            change = { entries -> if (replace) taken.sortedByDescending { it.time } else mergeHistory(entries, taken) },
            effect = { old, new ->
                // Entries the limits dropped at once were not taken in.
                val kept = new.mapTo(HashSet()) { it.key }
                HistoryImport(old, new, taken.count { it.key in kept })
            },
        )
        // The history was read above, so the change applied at once and what it replaced is known.
        return checkNotNull(done)
    }

    /**
     * Puts back the history [done] replaced, while the history is still the one it left; a change
     * made since would be lost otherwise, so then nothing changes.
     */
    fun undo(done: HistoryImport) = update { entries -> if (entries === done.after) done.before else entries }

    /**
     * The entry kept as [saved], a [savedForm], once the file is read, so a shortcut opened at
     * launch, or saved state brought back, still finds its entry. The search runs off the main
     * thread, since it classifies every entry and may hash the sensitive ones.
     */
    suspend fun findSaved(saved: String): HistoryEntry? {
        val all = entries.filterNotNull().first()
        return withContext(Dispatchers.Default) { all.find { isSaved(it, saved) } }
    }

    /**
     * The content kept as [saved], a [savedForm], once the file is read, so the name its entry has
     * is known: in [format] where [saved] holds the content itself, else as the history holds it, or
     * null when the history has none, as for sensitive content the settings do not keep.
     */
    suspend fun findSavedContent(saved: String, format: String): ReadContent? {
        if (!saved.startsWith(SAVED_TEXT)) return findSaved(saved)?.content
        val _ = entries.filterNotNull().first()
        return ReadContent.of(saved.removePrefix(SAVED_TEXT), format)
    }

    /**
     * The entry with [text], or null while the history has none, from once the file is read. Only
     * changes to that entry reach its collectors, so one control following one content is left
     * alone as the rest of the history changes.
     */
    fun entryOf(text: String): Flow<HistoryEntry?> =
        entries.filterNotNull().map { all -> all.find { it.key == historyKey(text) } }.distinctUntilChanged()

    /**
     * Records [content], read from a code that was shown or handed on, the one way scans enter
     * history. Sensitive content is left out where the settings say so; an entry it already has
     * stays as it was, and favoriting such content still keeps it, as the user asked for that.
     *
     * Returns when the same code, see [HistoryEntry.key], was last scanned before, favorites
     * included, or null when the history did not hold it: null too for content left out, and while
     * the file is still being read, when that is not known yet.
     */
    fun record(content: ReadContent): Long? {
        val kind = content.sensitiveKind
        if (kind != null && !AppSettings.of(context).keeps(kind).value) return null
        return addEntry(content.text, content.format)
    }

    private fun addEntry(text: String, format: String): Long? {
        val scanned = HistoryEntry(text, format, System.currentTimeMillis())
        return update(
            unread = null,
            change = { entries ->
                val entry = entries.find { it.key == scanned.key }?.copy(format = format, time = scanned.time) ?: scanned
                listOf(entry) + entries.filter { it.key != scanned.key }
            },
            effect = { before, _ -> before.find { it.key == scanned.key }?.time },
        )
    }

    /**
     * Makes the content a favorite or stops it being one, the one way everything that favorites
     * goes. Making it one asks for its name first where the settings say so and it has no name of
     * its own, or always where [askName] does, as naming and favoriting at once does; then nothing
     * changes until [nameFavorite].
     */
    fun requestFavorite(content: ReadContent, favorite: Boolean, askName: Boolean = false): FavoriteRequest {
        if (favorite) {
            val names = namesOf(content)
            if (askName || (AppSettings.of(context).namesFavorites.value && !names.hasOwnName)) {
                return FavoriteRequest.NeedsName(names.shortTitle)
            }
        }
        setFavorite(content, favorite)
        return FavoriteRequest.Done
    }

    /** The names [content] goes by, with the name the user gave its entry, if any. */
    fun namesOf(content: ReadContent): ContentNames =
        content.names(context, _entries.value?.find { it.key == historyKey(content.text) }?.label)

    /**
     * Makes the content a favorite under [name], which [requestFavorite] asked for; a blank one
     * leaves it showing its content.
     */
    fun nameFavorite(content: ReadContent, name: String) = setFavorite(content, true, name)

    /**
     * Favoriting content that is not in the history, such as a created code, adds it as well. An
     * entry that stops being a favorite also leaves the app shortcuts. A [label] given with a new
     * favorite names it in the same step, a blank one leaving it to show its content.
     */
    private fun setFavorite(content: ReadContent, favorite: Boolean, label: String? = null) = update { entries ->
        val text = content.text
        val key = historyKey(text)
        val now = System.currentTimeMillis()
        val old = entries.find { it.key == key }
        // A new favorite goes to the top, above whatever order the user gave the others.
        val top = (entries.filter { it.favorite }.minOfOrNull { it.favoriteRank } ?: 0) - 1
        val name = label?.let { ownLabel(content, it) }
        when {
            old == null && favorite ->
                listOf(HistoryEntry(text, content.format, now, favoritedAt = now, label = name, favoriteRank = top)) + entries
            old == null || old.favorite == favorite -> entries
            else -> entries.map {
                when {
                    it.key != key -> it
                    favorite -> it.copy(favoritedAt = now, favoriteRank = top, label = if (label != null) name else it.label)
                    else -> it.copy(favoritedAt = 0L, shortcut = false, favoriteRank = 0)
                }
            }
        }
    }

    /** Puts the favorites in the order of [texts], the favorites' contents; any left out keep their place after them. */
    fun setFavoriteOrder(texts: List<String>) = update { entries ->
        val ranks = texts.withIndex().associate { (index, text) -> historyKey(text) to index }
        entries.map { entry -> ranks[entry.key]?.takeIf { entry.favorite }?.let { entry.copy(favoriteRank = it) } ?: entry }
    }

    /** Moves the favorite with [text] to the top of the favorites. */
    fun moveFavoriteToTop(text: String) = moveFavorite(text) { 0 }

    private fun moveFavorite(text: String, to: (Int) -> Int) = update { entries ->
        val order = favoritesOf(entries).map { it.key }.toMutableList()
        val key = historyKey(text)
        val from = order.indexOf(key)
        if (from < 0) return@update entries
        order.removeAt(from)
        order.add(to(from).coerceIn(0, order.size), key)
        val ranks = order.withIndex().associate { (rank, value) -> value to rank }
        entries.map { entry -> ranks[entry.key]?.let { entry.copy(favoriteRank = it) } ?: entry }
    }

    /** Only favorites become shortcuts, and no more than [FavoriteShortcuts.MAX] of them, see [withinLimits]. */
    fun setShortcut(text: String, shortcut: Boolean) = update { entries ->
        entries.map { if (it.key == historyKey(text) && it.favorite) it.copy(shortcut = shortcut) else it }
    }

    /** A [label] that is no name of the user's own, see [ownLabel], removes the name. */
    fun rename(text: String, label: String) = update { entries ->
        entries.map { if (it.key == historyKey(text)) it.copy(label = ownLabel(it.content, label)) else it }
    }

    /**
     * [label] as a name the user gave the content, or null when it is none, see
     * [ContentNames.isOwnName]. Accepted unchanged, a title FerryQR shows anyway changes nothing, so
     * the content still counts as unnamed and goes on following its own title.
     */
    private fun ownLabel(content: ReadContent, label: String): String? =
        label.trim().takeIf { content.names(context, null).isOwnName(it) }

    /**
     * Deletes [deleted] in one change, so the page and the saved file see them go together, and
     * returns the entries it removed, as the history held them. An entry gone already, as one
     * deleted another way meanwhile, is not among them.
     */
    fun delete(deleted: Collection<HistoryEntry>): List<HistoryEntry> {
        val keys = deleted.mapTo(HashSet()) { it.key }
        return update(
            unread = emptyList(),
            change = { entries -> entries.filterNot { it.key in keys } },
            effect = { before, _ -> before.filter { it.key in keys } },
        )
    }

    /**
     * Puts deleted entries back where their times place them, except content scanned again since,
     * and returns those it put back, in the order of [deleted], each content once.
     */
    fun restore(deleted: List<HistoryEntry>): List<HistoryEntry> {
        val distinct = deleted.distinctBy { it.key }
        return update(
            unread = emptyList(),
            change = { entries ->
                val present = entries.mapTo(HashSet()) { it.key }
                (entries + distinct.filter { it.key !in present }).sortedByDescending { it.time }
            },
            // Compared with what the change leaves after the size limit, which can drop an old entry
            // put back at once.
            effect = { before, after ->
                val was = before.mapTo(HashSet()) { it.key }
                val now = after.mapTo(HashSet()) { it.key }
                distinct.filter { it.key !in was && it.key in now }
            },
        )
    }

    /** Removes every entry that is not a favorite. */
    fun clear() = update { entries -> entries.filter { it.favorite } }

    private fun update(change: (List<HistoryEntry>) -> List<HistoryEntry>): Unit = update(Unit, change) { _, _ -> }

    /**
     * Applies [change] and returns what [effect] finds it did, from the entries before and after it,
     * worked out under the same lock, so no other change comes between. While the file is still
     * being read, the change waits for it, and since what it will do is not known yet, this returns
     * [unread].
     */
    private fun <R> update(
        unread: R,
        change: (List<HistoryEntry>) -> List<HistoryEntry>,
        effect: (before: List<HistoryEntry>, after: List<HistoryEntry>) -> R,
    ): R {
        val result = synchronized(lock) {
            val current = _entries.value
            if (current == null) {
                pending += change
                return unread
            }
            val next = withinLimits(current, change(current))
            val did = effect(current, next)
            if (next == current) return did
            _entries.value = next
            did
        }
        val _ = saves.trySend(Unit)
        return result
    }

    /**
     * [after], what a change made of [before], held to the limits every change keeps to: entries
     * other than favorites past [MAX_ENTRIES] are dropped, except those the change itself took out
     * of the favorites, since one scanned long ago would otherwise vanish as it stops being a
     * favorite; the next change trims them as any other. No more than [FavoriteShortcuts.MAX]
     * favorites are shortcuts. Past that, the shortcuts the change brought in, such as those an undo
     * puts back, stop being shortcuts, so those the user sees in the launcher stay; any still too
     * many give way in the order of the favorites, the last first.
     */
    private fun withinLimits(before: List<HistoryEntry>, after: List<HistoryEntry>): List<HistoryEntry> {
        val others = after.filterNot { it.favorite }
        val dropped = if (others.size <= MAX_ENTRIES) emptySet() else {
            val unfavorited = before.filter { it.favorite }.mapTo(HashSet()) { it.key }
            others.filterNot { it.key in unfavorited }.drop(MAX_ENTRIES).toSet()
        }
        val limited = if (dropped.isEmpty()) after else after.filterNot { it in dropped }
        val shortcuts = favoritesOf(limited).filter { it.shortcut }
        if (shortcuts.size <= FavoriteShortcuts.MAX) return limited
        val had = before.filter { it.shortcut }.mapTo(HashSet()) { it.key }
        val (stayed, brought) = shortcuts.partition { it.key in had }
        val kept = (stayed + brought).take(FavoriteShortcuts.MAX).mapTo(HashSet()) { it.key }
        return limited.map { if (it.shortcut && it.key !in kept) it.copy(shortcut = false) else it }
    }

    /** What reading the file came to: the entries it could read, and whether saving may write over it. */
    private class FileRead(val entries: List<HistoryEntry>, val writable: Boolean = true)

    /**
     * The entries in the file, an entry that cannot be read left out. A file that cannot be read
     * in full is first set aside as it is, unless one already waits there, so the next save does
     * not leave it lost. A file whose bytes cannot be read at all is copied aside as a file, and
     * where that copy cannot be made, saving must not write over it.
     */
    private fun read(): FileRead {
        val bytes = try {
            file.readFully()
        } catch (e: Exception) {
            // A file that is there but cannot be opened is reported as not found too, and it holds
            // the only copy of the history, so only a file that is missing counts as an empty one.
            if (e is FileNotFoundException && !file.baseFile.exists()) return FileRead(emptyList())
            return FileRead(emptyList(), writable = setAside { file.baseFile.copyTo(unreadable) })
        }
        val decoded = HistoryJson.decode(bytes)
        // Without the copy the file is still read as far as it can be; only exporting it is lost.
        if (decoded?.whole != true) setAside { unreadable.writeBytes(bytes) }
        return FileRead(decoded?.entries.orEmpty())
    }

    /**
     * Keeps the history file that could not be read in full at [unreadable] through [copy], where
     * [damaged] offers it for exporting. False when it is not kept: one set aside earlier already
     * waits there and is not written over, or the copy failed, which leaves no part of it behind.
     */
    private fun setAside(copy: () -> Unit): Boolean {
        if (unreadable.exists()) return false
        return try {
            copy()
            true
        } catch (e: Exception) {
            unreadable.delete()
            false
        }
    }

    private fun save(entries: List<HistoryEntry>) {
        val stream = try {
            file.startWrite()
        } catch (e: Exception) {
            return
        }
        try {
            stream.write(HistoryJson.encode(entries))
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
        }
    }

    companion object {
        @Volatile
        private var instance: HistoryStore? = null

        /** The favorites among [entries], in the order history shows them and shortcuts follow. */
        fun favoritesOf(entries: List<HistoryEntry>): List<HistoryEntry> =
            entries.filter { it.favorite }.sortedWith(compareBy<HistoryEntry> { it.favoriteRank }.thenByDescending { it.favoritedAt })

        fun get(context: Context): HistoryStore = instance ?: synchronized(this) {
            instance ?: HistoryStore(context.applicationContext).also { instance = it }
        }
    }
}
