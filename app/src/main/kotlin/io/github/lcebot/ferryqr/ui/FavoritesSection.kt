package io.github.lcebot.ferryqr.ui

import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import io.github.lcebot.ferryqr.FavoriteLayout
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.history.HistoryEntry

/**
 * From this many favorites, where tiles would take at most half the rows the list does, history
 * suggests tiles once.
 */
private const val SUGGEST_TILES_AT = 6

/**
 * The favorites as the history page shows them, worked out in one place from the favorites, the
 * settings that lay them out and the widths their tiles measure, so the page only shows what this
 * says. They show in [layout], as rows of the list or as tiles; they fold when [foldable], and
 * folded while [folded], to the first rows, hiding [hiddenCount] of them. The list shows [rows],
 * the favorites' rows in the order shown, and the tiles are laid out from [tiles] as [arrangement]
 * with [rowsShown] of their rows in view. Both show the favorites' contents in [order]. They can be
 * picked up and moved only while [movable]. Only the list has a mode for moving them, [reorderable]
 * with more than one favorite and [reordering] while it is on, since tiles are dragged straight
 * away. [suggestTiles] says the moment has come to suggest tiles.
 */
internal class FavoritesSection(
    val layout: FavoriteLayout,
    val foldable: Boolean,
    val folded: Boolean,
    val hiddenCount: Int,
    val rows: List<HistoryEntry>,
    val tiles: TileInputs,
    val arrangement: TileArrangement,
    val rowsShown: Int,
    val order: List<String>,
    val movable: Boolean,
    val reorderable: Boolean,
    val reordering: Boolean,
    val suggestTiles: Boolean,
) {
    val tiled: Boolean get() = layout != FavoriteLayout.LIST
}

/**
 * The favorites section for [favorites], shown by the [names] they go by, which may name more
 * favorites than are shown, in [layout], [folded] or not to [foldedRows], in a page [available]
 * pixels wide inside its margins. [tilesSuggested] says whether tiles were suggested already.
 * While [searching], [favorites] are only those the search matches, so they show unfolded, and
 * they stay where they are: an order moved among some of the favorites says nothing of where the
 * others go. Nor are tiles suggested for a part of the favorites. It is built again only when one
 * of these changes, or the order [session] moves the favorites into while one is moved, and once
 * composed it hands the order it shows to [session].
 */
@Composable
internal fun rememberFavoritesSection(
    favorites: List<HistoryEntry>,
    names: List<ContentNames>,
    layout: FavoriteLayout,
    folded: Boolean,
    foldedRows: Int,
    tilesSuggested: Boolean,
    available: Int,
    searching: Boolean,
    session: FavoriteDragSession,
): FavoritesSection {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    // Tiles are as wide as their names, measured before they are laid out, so the rows they fill
    // are known for folding them and for suggesting them.
    val widths = rememberTileWidths(names, with(density) { tileChrome(layoutDirection).roundToPx() })
    val gap = with(density) { ListItemDefaults.SegmentedGap.roundToPx() }
    val column = with(density) { GRID_COLUMN.roundToPx() }
    // Read here rather than while building, so moving a favorite builds the section again.
    val moved = if (session.engaged) session.order.toList() else null
    val reordering = session.active
    val section = remember(
        favorites, layout, folded, foldedRows, tilesSuggested, widths, available, gap, column, moved, reordering, searching,
    ) {
        val current = favorites.map { it.text }
        // What the history changed while a favorite is moved is merged in here rather than once the
        // section is composed, so a favorite added meanwhile joins the favorites in the same frame
        // as it leaves the rest of the history.
        val order = moved?.let { syncOrder(it, current) } ?: current
        if (layout != FavoriteLayout.LIST) {
            val columns = if (layout == FavoriteLayout.GRID) gridColumns(available, gap, column) else null
            val tiles = TileInputs(order, widths, available, gap, columns)
            val arrangement = tiles.arrange()
            val foldable = !searching && arrangement.rows > foldedRows
            FavoritesSection(
                layout = layout,
                foldable = foldable,
                folded = folded,
                hiddenCount = arrangement.spots.count { it.row >= foldedRows },
                rows = emptyList(),
                tiles = tiles,
                arrangement = arrangement,
                rowsShown = if (foldable && folded) foldedRows else arrangement.rows,
                order = order,
                movable = !searching,
                reorderable = false,
                reordering = false,
                suggestTiles = false,
            )
        } else {
            // Folded, the favorites show their first few rows, which in the list are favorites.
            val foldable = !searching && favorites.size > foldedRows && !reordering
            val ordered = if (moved == null) {
                favorites
            } else {
                val byKey = favorites.associateBy { it.text }
                order.mapNotNull { byKey[it] }
            }
            // Tiles fit as many favorites in a row as their names allow; once there are enough
            // favorites that tiles would at least halve their rows, history suggests them, once.
            // The tiles are arranged for that only while the suggestion can still be made.
            val suggestible = !searching && !tilesSuggested && !reordering && favorites.size >= SUGGEST_TILES_AT
            val worthTiles = suggestible &&
                arrangeTiles(current, { widths[it] ?: 0 }, available, gap, null).rows * 2 <= favorites.size
            FavoritesSection(
                layout = layout,
                foldable = foldable,
                folded = folded,
                hiddenCount = favorites.size - foldedRows,
                rows = if (foldable && folded) ordered.take(foldedRows) else ordered,
                tiles = TileInputs.NONE,
                arrangement = TileInputs.NONE.arrange(),
                rowsShown = 0,
                order = order,
                movable = !searching,
                reorderable = !searching && favorites.size > 1,
                reordering = reordering,
                suggestTiles = worthTiles,
            )
        }
    }
    SideEffect { session.shown(section.order) }
    return section
}
