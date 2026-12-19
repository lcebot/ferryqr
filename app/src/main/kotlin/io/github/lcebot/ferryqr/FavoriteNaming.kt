package io.github.lcebot.ferryqr

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.lcebot.ferryqr.dispatch.ReadContent
import io.github.lcebot.ferryqr.history.HistoryStore
import io.github.lcebot.ferryqr.history.savedForm
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Content waiting to be named as it becomes a favorite, and the name its dialog starts from. */
class FavoriteNaming(val content: ReadContent, val initialName: String)

/** Where content waits to be named as it becomes a favorite, which the page shows in a dialog. */
interface NamingHost {
    /** Shows the dialog that names [naming]'s content, or with null closes it. */
    fun showNaming(naming: FavoriteNaming?)
}

/** The keys a dialog is kept under in saved state. */
private const val DIALOG_KEY = "dialog"
private const val DIALOG_CONTENT_KEY = "dialog-content"
private const val DIALOG_FORMAT_KEY = "dialog-format"

/** What each dialog is kept as. */
private const val CLEAR_DIALOG = "clear"
private const val SUGGEST_TILES_DIALOG = "suggest-tiles"
private const val RENAME_DIALOG = "rename"
private const val NAME_FAVORITE_DIALOG = "name-favorite"

/**
 * Keeps a page's dialog in its saved state, the one way every dialog is kept there: by its kind
 * and, for a dialog about content, that content only as its [savedForm] with its format, so content
 * of a sensitive kind the settings do not keep never goes there itself. Brought back, a dialog about
 * content that cannot be found again stays closed.
 */
internal class SavedDialog(
    private val saved: SavedStateHandle,
    private val store: HistoryStore,
    private val settings: AppSettings,
) {
    fun keep(dialog: HistoryDialog?) {
        val content = when (dialog) {
            is HistoryDialog.Rename -> dialog.entry.content
            is HistoryDialog.NameFavorite -> dialog.naming.content
            HistoryDialog.Clear, HistoryDialog.SuggestTiles, is HistoryDialog.Import, null -> null
        }
        saved[DIALOG_KEY] = when (dialog) {
            HistoryDialog.Clear -> CLEAR_DIALOG
            HistoryDialog.SuggestTiles -> SUGGEST_TILES_DIALOG
            is HistoryDialog.Rename -> RENAME_DIALOG
            is HistoryDialog.NameFavorite -> NAME_FAVORITE_DIALOG
            // The file read for an import stays in memory only, see [HistoryDialog.Import].
            is HistoryDialog.Import, null -> null
        }
        saved[DIALOG_CONTENT_KEY] = content?.let { savedForm(it, settings) }
        saved[DIALOG_FORMAT_KEY] = content?.format
    }

    /**
     * Brings back the dialog kept, if any, through [show]: one about nothing at once, and one about
     * content once the history is read, closed when the content is gone by then. One the page has
     * opened or closed meanwhile is left as the page left it.
     */
    suspend fun restore(show: (HistoryDialog?) -> Unit) {
        val kind = saved.get<String>(DIALOG_KEY) ?: return
        val content = saved.get<String>(DIALOG_CONTENT_KEY)
        val format = saved.get<String>(DIALOG_FORMAT_KEY).orEmpty()
        val dialog = when (kind) {
            CLEAR_DIALOG -> HistoryDialog.Clear
            SUGGEST_TILES_DIALOG -> HistoryDialog.SuggestTiles
            RENAME_DIALOG -> content?.let { store.findSaved(it) }?.let { HistoryDialog.Rename(it) }
            NAME_FAVORITE_DIALOG -> content?.let { store.findSavedContent(it, format) }?.let {
                HistoryDialog.NameFavorite(FavoriteNaming(it, store.namesOf(it).shortTitle))
            }
            else -> null
        }
        val stillKept = saved.get<String>(DIALOG_KEY) == kind && saved.get<String>(DIALOG_CONTENT_KEY) == content
        if (stillKept) show(dialog)
    }
}

/**
 * Naming content as it becomes a favorite on the pages that have no dialogs of their own to keep:
 * the scanner, the create page and the image sheet. The content is held in memory across a
 * configuration change and kept in saved state as [SavedDialog] keeps every dialog.
 */
class FavoriteNamingModel(app: Application, saved: SavedStateHandle) : AndroidViewModel(app), NamingHost {
    private val kept = SavedDialog(saved, HistoryStore.get(app), AppSettings.of(app))

    private val _naming = MutableStateFlow<FavoriteNaming?>(null)
    val naming: StateFlow<FavoriteNaming?> = _naming.asStateFlow()

    init {
        // A model made again after the process was let go finds the naming it kept.
        viewModelScope.launch { kept.restore { showNaming((it as? HistoryDialog.NameFavorite)?.naming) } }
    }

    override fun showNaming(naming: FavoriteNaming?) {
        _naming.value = naming
        kept.keep(naming?.let { HistoryDialog.NameFavorite(it) })
    }
}
