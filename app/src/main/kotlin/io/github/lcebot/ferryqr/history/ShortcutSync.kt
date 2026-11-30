package io.github.lcebot.ferryqr.history

import android.app.Application
import android.content.Context
import android.os.LocaleList
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import io.github.lcebot.ferryqr.AppSettings
import io.github.lcebot.ferryqr.configurationChanges
import io.github.lcebot.ferryqr.content.Kind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Keeps the app shortcuts in line with the favorites in [entries]. Shortcuts outlive the process,
 * so the first pass brings them in line with the history as it was read; after that a pass follows
 * each change to what they show or carry, as [shortcutView] tells, and each change around them that
 * makes them out of date. Passes asked for while one runs merge into one, made with the latest
 * entries.
 */
internal class ShortcutSync(private val context: Context, private val entries: StateFlow<List<HistoryEntry>?>) {

    /** The languages the shortcuts were last labelled in, null until the system first takes them. */
    @Volatile
    private var languages: LocaleList? = null

    /** The colours the shortcuts' icons were last drawn in, null until the system first takes them. */
    @Volatile
    private var colors: Pair<Int, Int>? = null

    /**
     * Whether the system refused the shortcuts when they were last brought in line, so the app's
     * next coming to the foreground tries once more.
     */
    @Volatile
    private var refused = false

    /** Runs for as long as the caller's scope does, which keeps it off the main thread. */
    suspend fun run() {
        merge(
            entries.filterNotNull().map { shortcutView(it) }.distinctUntilChanged().map { },
            outOfDate(),
        )
            .conflate()
            .collect { sync(HistoryStore.favoritesOf(entries.value.orEmpty())) }
    }

    /** Changes that leave the shortcuts out of date though the favorites are unchanged. */
    private fun outOfDate(): Flow<Unit> = merge(
        // Unnamed shortcuts are labelled with titles in the app's language, and their icons are drawn
        // in the system's accent colours, which follow the wallpaper, so a new language or new colours
        // bring them in line again. Before they are first made there is nothing to make again, since
        // that first time takes the language and colours of the moment.
        (context as Application).configurationChanges()
            .filter { configuration ->
                val labelled = languages
                val drawn = colors
                (labelled != null && configuration.locales != labelled) ||
                    (drawn != null && FavoriteShortcuts.iconColors(context) != drawn)
            }
            .map { },
        // Each shortcut carries its entry in the saved form, which depends on whether the settings
        // keep the entry's kind, so a change to any of them brings the shortcuts in line again, and a
        // pinned shortcut carries the text itself only while its kind is kept.
        AppSettings.of(context).kept.drop(1).map { },
        // A launcher that refuses the shortcuts may well refuse them again, and each try costs binder
        // calls and drawing icons, so a refusal waits for the app's next coming to the foreground,
        // when the system also lifts its rate limit. A change to what the shortcuts show still brings
        // them in line at once.
        ProcessLifecycleOwner.get().lifecycle.currentStateFlow
            .map { it.isAtLeast(Lifecycle.State.STARTED) }
            .distinctUntilChanged()
            .filter { it && refused }
            .map { },
    )

    /**
     * Brings the shortcuts in line with [favorites]. The languages and colours they were made in
     * count as applied only once the system takes every change: it refuses changes from an app it
     * rate-limits, as it may one in the background, where a new language or wallpaper usually finds
     * it. Refused, they are tried again when the app next comes to the foreground.
     */
    private fun sync(favorites: List<HistoryEntry>) {
        val labelledIn = context.resources.configuration.locales
        val drawnIn = FavoriteShortcuts.iconColors(context)
        val applied = try {
            FavoriteShortcuts.update(context, favorites)
        } catch (e: Exception) {
            false
        }
        if (applied) {
            languages = labelledIn
            colors = drawnIn
        }
        refused = !applied
    }

    /**
     * What the app shortcuts show of [entries], which brings them in line only when it changes: the
     * shortcut favorites in the order of the favorites, which the launcher ranks them by, so moving
     * one past another reorders them there too, each by its content, short title and kind; and every
     * favorite by what names it, which decides the pinned shortcuts that stay enabled and how they
     * are labelled. When a favorite was made or how the favorites around the shortcuts are ordered
     * changes nothing shown, so neither counts.
     */
    private fun shortcutView(entries: List<HistoryEntry>): ShortcutView {
        val favorites = HistoryStore.favoritesOf(entries)
        return ShortcutView(
            shortcuts = favorites.filter { it.shortcut }.map { entry ->
                val names = entry.content.names(context, entry.label)
                ShortcutFace(entry.text, names.shortTitle, names.kind)
            },
            favorites = favorites.mapTo(HashSet()) { FavoriteName(it.text, it.format, it.label) },
        )
    }

    private data class ShortcutFace(val text: String, val shortTitle: String, val kind: Kind)

    /** A favorite's content and its name, from which a pinned shortcut's title and kind follow. */
    private data class FavoriteName(val text: String, val format: String, val label: String?)

    private data class ShortcutView(val shortcuts: List<ShortcutFace>, val favorites: Set<FavoriteName>)
}
