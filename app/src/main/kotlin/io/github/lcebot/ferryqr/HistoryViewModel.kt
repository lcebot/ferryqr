package io.github.lcebot.ferryqr

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.lcebot.ferryqr.dispatch.CardSource
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.dispatch.Origin
import io.github.lcebot.ferryqr.dispatch.ReadContent
import io.github.lcebot.ferryqr.dispatch.ResultCard
import io.github.lcebot.ferryqr.history.HistoryDays
import io.github.lcebot.ferryqr.history.HistoryEntry
import io.github.lcebot.ferryqr.history.HistoryImport
import io.github.lcebot.ferryqr.history.HistoryStore
import io.github.lcebot.ferryqr.history.ImportFile
import io.github.lcebot.ferryqr.history.savedForm
import java.io.InputStream
import java.io.OutputStream
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The history split the way its page shows it: favorites in their order, then the other entries. */
class HistoryLists private constructor(
    val all: List<HistoryEntry>,
    private val names: Map<String, ContentNames>,
) {
    val favorites: List<HistoryEntry> = HistoryStore.favoritesOf(all)
    val recent: List<HistoryEntry> = all.filterNot { it.favorite }
    val favoritesByKey: Map<String, HistoryEntry> = favorites.associateBy { it.key }

    /** The names of the favorites, in their order, which the tiles' widths are measured from. */
    val favoriteNames: List<ContentNames> = favorites.map { names.getValue(it.key) }

    /** The other entries by the day they were scanned on, newest first, in the time zone of the phone. */
    val days: Map<LocalDate, List<HistoryEntry>> = ZoneId.systemDefault().let { zone ->
        recent.groupBy { HistoryDays.of(it.time, zone) }
    }

    /** The names [entry] is shown by, or null for an entry these lists do not hold as it is, such as one deleted. */
    fun namesOf(entry: HistoryEntry): ContentNames? =
        names[entry.key]?.takeIf { it.content.format == entry.format && it.label == entry.label }

    /**
     * These lists cut to the entries [query] matches, as [ContentNames.matches] tells, by the names
     * these lists made already, so a search names nothing again.
     */
    fun matching(query: String): HistoryLists = HistoryLists(all.filter { names.getValue(it.key).matches(query) }, names)

    companion object {
        /**
         * The lists of [entries] in the language of [context] when every entry is named in it
         * already, so making them takes no time, else null.
         */
        fun ifNamed(context: Context, entries: List<HistoryEntry>): HistoryLists? {
            val names = HashMap<String, ContentNames>(entries.size)
            for (entry in entries) {
                names[entry.key] = ReadContent.knownNames(context, entry.text, entry.format, entry.label) ?: return null
            }
            return HistoryLists(entries, names)
        }

        /**
         * The lists of [entries] in the language of [context], naming every entry not named yet,
         * which runs the patterns of every link FerryQR knows on each. It stops between entries once
         * cancelled, so a newer history waits for one entry at most; the names already made stay
         * known to [ReadContent], so the next pass does not make them again.
         */
        suspend fun named(context: Context, entries: List<HistoryEntry>): HistoryLists {
            val names = HashMap<String, ContentNames>(entries.size)
            for (entry in entries) {
                currentCoroutineContext().ensureActive()
                names[entry.key] = entry.content.names(context, entry.label)
            }
            return HistoryLists(entries, names)
        }
    }
}

/**
 * Where undoing deletions stands. Entries deleted one after another join one session, which one
 * undo brings back together; its [id] tells sessions apart, counting up from 1.
 */
sealed interface UndoState {
    val id: Long

    /** Session [id] holds [count] entries deleted, which one undo can still bring back. */
    data class Active(override val id: Long, val count: Int) : UndoState

    /** Undoing session [id] brought back the entries with the contents [texts], in the order they were deleted. */
    data class Restored(override val id: Long, val texts: List<String>) : UndoState

    /** The deletions of session [id] were let go for good, or [id] is 0 before any session. */
    data class Ended(override val id: Long) : UndoState
}

/** The key the open card is kept under, so it comes back after the process is let go. */
private const val SHOWING_KEY = "showing"

/**
 * A dialog the history page shows over its list, kept across a configuration change and, through
 * [SavedDialog], the process being let go.
 */
sealed interface HistoryDialog {
    data object Clear : HistoryDialog

    /**
     * Asks how to import [file], read already, which waits here meanwhile. It is not kept in saved
     * state, so after the process is let go this dialog does not come back, and the file is picked
     * again.
     */
    class Import(val file: ImportFile.Ready) : HistoryDialog

    /** Suggests tiles, which history does once, when enough favorites would fill fewer rows as tiles. */
    data object SuggestTiles : HistoryDialog

    data class Rename(val entry: HistoryEntry) : HistoryDialog

    /** Names content as it becomes a favorite, which it does only once named. */
    data class NameFavorite(val naming: FavoriteNaming) : HistoryDialog
}

/**
 * What the history page shows and does: the entries, the favorites folded or not, the dialog open
 * and the card shown, and the entries deleted while their deletion can be undone.
 */
class HistoryViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app), NamingHost {
    private val store = HistoryStore.get(app)
    val settings = AppSettings.of(app)
    private val keptDialog = SavedDialog(saved, store, settings)

    /** The languages the app shows text in, which the names in the lists are made in. */
    private val languages = app.languages(viewModelScope)

    /**
     * The entries with the names each is shown by, or null while the history is still being read.
     * Naming content runs the patterns of every link FerryQR knows, so lists holding entries not
     * named yet in the current language are made off the main thread. When every entry is named,
     * as after a delete, a favorite or a reorder, or on a page opened again, the lists are made on
     * the main thread at once, so the change reaches the rows in its own frame and the page shows
     * its list from the first frame. A change made while entries are still being named, as after a
     * change of language, calls that naming off rather than waiting behind it.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val lists: StateFlow<HistoryLists?> = combine(store.entries, languages) { entries, _ -> entries }
        .mapLatest { entries ->
            entries?.let { HistoryLists.ifNamed(app, it) ?: withContext(Dispatchers.Default) { HistoryLists.named(app, it) } }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, store.entries.value?.let { HistoryLists.ifNamed(app, it) })

    private val _dialog = MutableStateFlow<HistoryDialog?>(null)
    val dialog: StateFlow<HistoryDialog?> = _dialog.asStateFlow()

    /** The entry whose card is open. */
    private val _showing = MutableStateFlow<HistoryEntry?>(null)
    val showing: StateFlow<HistoryEntry?> = _showing.asStateFlow()

    private val cards = CardHolder(app, viewModelScope, languages)

    /** The card of the entry [showing] shows, with its code drawn again. */
    val card: StateFlow<ResultCard?> = cards.card

    private var sessions = 0L

    /**
     * The entries the current session holds, by content, in the order each content was first
     * deleted. Content deleted again keeps the copy deleted last, so undo brings back the latest.
     */
    private val deleted = LinkedHashMap<String, HistoryEntry>()

    private val _undo = MutableStateFlow<UndoState>(UndoState.Ended(0L))

    /**
     * Where undoing the deletions stands. It outlives the page's composition, so a page composed
     * again offers the undo again. A tile or row swiped away waits out of sight where it flew to
     * until its session is undone or ends, so undoing flies it back into its place.
     */
    val undo: StateFlow<UndoState> = _undo.asStateFlow()

    private val _imported = MutableStateFlow<HistoryImport?>(null)

    /**
     * The last import while one undo can still put back the history it changed. Undoing deletions
     * and undoing an import are never offered together: an import ends the chance to undo the
     * deletions before it, and any later change to the history ends the chance to undo an import,
     * since undoing it would lose that change.
     */
    val imported: StateFlow<HistoryImport?> = _imported.asStateFlow()

    /** Whether a history file that could not be read in full waits to be exported or let go. */
    val damaged: StateFlow<Boolean> = store.damaged

    init {
        // A view model made again after the process was let go finds the card and the dialog it
        // kept. Those about content wait for the history to be read and stay closed when the
        // content is gone by then, or when the page has opened or closed one meanwhile.
        viewModelScope.launch { keptDialog.restore(::show) }
        viewModelScope.launch {
            store.entries.collect { entries -> if (_imported.value?.let { entries !== it.after } == true) _imported.value = null }
        }
        saved.get<String>(SHOWING_KEY)?.let { kept ->
            viewModelScope.launch {
                val entry = store.findSaved(kept)
                if (saved.get<String>(SHOWING_KEY) == kept) open(entry)
            }
        }
    }

    /** Writes the history file that could not be read in full to [out]; false when that fails. Kept until [forgetDamaged]. */
    fun exportDamaged(out: OutputStream): Boolean = store.exportDamaged(out)

    fun forgetDamaged() = store.forgetDamaged()

    /** Writes the history to [out]; false when that fails. */
    suspend fun export(out: OutputStream): Boolean = store.export(out)

    /** Reads the history [input] holds for importing and closes it, which changes nothing yet. */
    suspend fun readImport(input: InputStream): ImportFile = store.readImport(input)

    /**
     * Closes the dialog that asked how to import [file] and imports it, merged in or with [replace]
     * in its place, which [imported] then offers to undo.
     */
    fun import(file: ImportFile.Ready, replace: Boolean) {
        show(null)
        viewModelScope.launch {
            val done = store.import(file, replace)
            deletesDone()
            _imported.value = done
        }
    }

    /** Puts back the history as it was before the last import. */
    fun undoImport() {
        val done = _imported.value ?: return
        _imported.value = null
        store.undo(done)
    }

    /** The chance to undo the last import has passed. */
    fun importDone() {
        _imported.value = null
    }

    fun show(dialog: HistoryDialog?) {
        _dialog.value = dialog
        keptDialog.keep(dialog)
    }

    override fun showNaming(naming: FavoriteNaming?) = show(naming?.let { HistoryDialog.NameFavorite(it) })

    fun open(entry: HistoryEntry?) {
        // Another entry's card never stands in for the one opened, while the same entry opened
        // again keeps its card until it is built again.
        val same = entry != null && entry.key == _showing.value?.key
        _showing.value = entry
        saved[SHOWING_KEY] = entry?.let { savedForm(it.content, settings) }
        cards.show(entry?.let { CardSource.Read(it.content, Origin.HISTORY, it.time) }, keep = same)
    }

    /**
     * Opens the entry kept as [saved], a [savedForm] from a favorite's app shortcut, once the history
     * is read. The page asks only when it first starts, and the search runs in the view model's
     * scope, so the activity being made again before the history is read does not lose it.
     */
    fun openSavedOnce(saved: String) {
        viewModelScope.launch { store.findSaved(saved)?.let(::open) }
    }

    /**
     * Deletes [entries]. Those the history still held join the deletions the current undo would
     * bring back, each content once, which starts a session when none is active. Returns the id of
     * the session that holds [entries] deleted, or 0 when none does, as for an entry deleted another
     * way before a chance to undo that passed.
     */
    fun delete(entries: List<HistoryEntry>): Long {
        val removed = store.delete(entries)
        val active = _undo.value as? UndoState.Active
        if (removed.isNotEmpty()) {
            importDone()
            val id = active?.id ?: ++sessions
            removed.forEach { deleted[it.key] = it }
            _undo.value = UndoState.Active(id, deleted.size)
        }
        val session = _undo.value as? UndoState.Active ?: return 0L
        return if (entries.any { it.key in deleted }) session.id else 0L
    }

    /**
     * Brings back every entry deleted since the chance to undo last passed, except content scanned
     * again since, and tells [undo] which came back, in the order they were deleted.
     */
    fun undoDeletes() {
        val active = _undo.value as? UndoState.Active ?: return
        val restored = store.restore(deleted.values.toList())
        deleted.clear()
        _undo.value = UndoState.Restored(active.id, restored.map { it.text })
    }

    /** The chance to undo the deletions so far has passed. */
    fun deletesDone() {
        val active = _undo.value as? UndoState.Active ?: return
        deleted.clear()
        _undo.value = UndoState.Ended(active.id)
    }

    fun rename(entry: HistoryEntry, name: String) {
        store.rename(entry.key, name)
        show(null)
    }

    fun setShortcut(entry: HistoryEntry, shortcut: Boolean) = store.setShortcut(entry.key, shortcut)

    fun moveToTop(entry: HistoryEntry) = store.moveFavoriteToTop(entry.key)

    fun setOrder(texts: List<String>) = store.setFavoriteOrder(texts)

    /** Clears the history, which also ends the chance to undo earlier deletions or an import. */
    fun clear() {
        store.clear()
        deletesDone()
        importDone()
        show(null)
    }

    fun setFolded(folded: Boolean) {
        settings.favoritesFolded.value = folded
    }

    /** Suggests tiles, once. */
    fun suggestTiles() {
        if (settings.tilesSuggested.value) return
        settings.tilesSuggested.value = true
        show(HistoryDialog.SuggestTiles)
    }

    fun useTiles() {
        settings.favoriteTiles.value = true
        show(null)
    }
}
