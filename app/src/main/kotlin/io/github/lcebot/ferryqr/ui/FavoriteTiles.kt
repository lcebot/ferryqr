@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.history.HistoryEntry

/**
 * The list item's own space between its leading content and its text. A tile is laid out as a
 * history row is, with the list item's own padding, so it stands as tall as the rows below it: its
 * avatar, then its name over its kind.
 */
private val TILE_ICON_GAP = 12.dp

/**
 * What a tile adds beside its text: the list item's padding at both ends, the icon and the space
 * after it, with a pixel to spare so rounding never cuts the text short.
 */
internal fun tileChrome(layoutDirection: LayoutDirection): Dp {
    val padding = ListItemDefaults.ContentPadding
    return padding.calculateStartPadding(layoutDirection) + ENTRY_AVATAR + TILE_ICON_GAP +
        padding.calculateEndPadding(layoutDirection) + 1.dp
}

/** Columns of the grid are at least this wide, which makes four across a phone held upright. */
internal val GRID_COLUMN = 80.dp

/** The group the tiles form for a swipe. */
internal const val TILES_GROUP = "favorites:tiles"

/**
 * The favorites as tiles. A tap opens one, and a swipe deletes it or takes it out of the favorites
 * as a swipe on a row does, the tiles around it leaning with it. A long press lifts it and opens
 * its menu, unfolding the favorites first, and dragging it then closes the menu and moves it into
 * the place of the tile it is held over, [session] keeping the order once it is let go. Tiles
 * slide into their new places, and come and go fading and growing or shrinking, on the theme's
 * motion. [namesOf] gives the names the history lists show an entry by, as each tile shows it.
 * A tile let go glides into its place on the spec [settleSpec] gives then, the one the rows of the
 * same [session] glide on.
 */
@Composable
internal fun FavoriteTiles(
    board: TileBoard,
    session: FavoriteDragSession,
    settleSpec: () -> FiniteAnimationSpec<Rect>,
    favorites: Map<String, HistoryEntry>,
    namesOf: (HistoryEntry) -> ContentNames?,
    inputs: TileInputs,
    arrangement: TileArrangement,
    rowsShown: Int,
    list: MagneticList,
    actions: EntryActions,
    onLift: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val heightSpec = motion.defaultSpatialSpec<Size>()
    val move by rememberUpdatedState(motion.defaultSpatialSpec<Rect>())
    // Where each tile is in the order, for the actions that move it a place at a time.
    val places = remember(inputs.keys) { inputs.keys.withIndex().associate { (index, key) -> key to index } }
    val present = remember(inputs.keys, favorites) { inputs.keys.mapNotNull { favorites[it] } }
    val tiles = board.tiles(present) { tileVisible(it, gone = false, session, arrangement, rowsShown) }
    SideEffect { board.composed(tiles, inputs, arrangement, rowsShown) }
    DisposableEffect(board) { onDispose { board.left() } }

    FollowDropZone(board.zone, shown = session.zoneShown(board)) { board.zoneTarget }
    LaunchedEffect(board) { board.follow { move } }

    Layout(
        content = {
            tiles.forEach { tile ->
                // Each tile composes on its own, so a change to one tile leaves the others be.
                key(tile.record) {
                    TileSlot(
                        record = tile.record,
                        entry = tile.entry,
                        gone = tile.gone,
                        board = board,
                        session = session,
                        settleSpec = settleSpec,
                        list = list,
                        arrangement = arrangement,
                        rowsShown = rowsShown,
                        index = places[tile.record.key] ?: -1,
                        last = inputs.keys.lastIndex,
                        listed = namesOf(tile.entry),
                        actions = actions,
                        onLift = onLift,
                    )
                }
            }
            Box(Modifier.dropZone(board.zone) { size.toRect() })
        },
        // The list moves the rows below along with the tiles as they fold and unfold, bringing rows
        // into view and out of it as a scroll would, rather than all at once. The board learns how
        // much of the tiles that shows, which a tile at rest is cut off at.
        modifier = modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                board.shownHeight = placeable.height
                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
            }
            .animateSize(heightSpec),
        measurePolicy = { measurables, constraints -> board.measure(this, measurables, constraints, tiles) },
    )
}

/**
 * One tile of the favorites, [record], showing [entry], or the entry it was last listed as while
 * [gone]. It is [index] in the order, of which [last] is the last place, and [listed] gives the
 * names the history lists show it by.
 */
@Composable
private fun TileSlot(
    record: TileRecord,
    entry: HistoryEntry,
    gone: Boolean,
    board: TileBoard,
    session: FavoriteDragSession,
    settleSpec: () -> FiniteAnimationSpec<Rect>,
    list: MagneticList,
    arrangement: TileArrangement,
    rowsShown: Int,
    index: Int,
    last: Int,
    listed: ContentNames?,
    actions: EntryActions,
    onLift: () -> Unit,
) {
    val tile = record.key
    val density = LocalDensity.current
    val detachAt = with(density) { DETACH_AT.toPx() }
    val motion = MaterialTheme.motionScheme
    val showSpec = motion.defaultEffectsSpec<Float>()
    val growSpec = motion.defaultSpatialSpec<Float>()
    val laidOut by rememberUpdatedState(arrangement)
    val grip = rememberFavoriteGrip(tile, session, board, alongList = false, settle = settleSpec)
    val visible = tileVisible(tile, gone, session, arrangement, rowsShown)
    val magnet = rememberMagnet(list, tile, detachAt, NEAR_TILE_SHARE) { pull -> board.relation(pull, tile, laidOut) }
    val swipe = rememberEntrySwipe(
        entry = entry,
        group = TILES_GROUP,
        index = 0,
        list = list,
        magnet = magnet,
        onDelete = actions.onDelete,
        onFavorite = actions.onFavorite,
        leavesOnFavorite = true,
        listed = !gone,
        swipe = record.swipe,
        // The tiles keep a gone tile where it was until its swipe hides it, so the swipe's fade is
        // the one a tile swiped away takes.
        containerFades = false,
    )
    val presence = list.departures.presenceOf(tile)
    val hidden = swipe.hidden
    LaunchedEffect(visible, gone, presence, hidden) {
        when {
            // One swiped away has left the screen, and its swipe hides it once what it showed
            // behind it has faded at its last place, the only fade it takes, as the tiles around it
            // close the gap. Deleted, it waits there while undoing can bring it back; taken out of
            // the favorites, it goes.
            gone && swipe.acting && presence != Presence.Returning ->
                if (hidden && presence == Presence.Normal) board.forget(record)
            // Brought back by undo, it flies back into its place in its turn, in view at once rather
            // than fading in, as is one still flying off. Its place in a folded row is hidden, so
            // there it stays out of sight rather than flying in below the favorites, over the rows
            // under them.
            swipe.showsAtOnce(presence) -> record.show.snap(visible)
            else -> {
                record.show.show(visible, showSpec, growSpec)
                if (gone) board.forget(record)
            }
        }
    }
    val spot = arrangement.byKey[tile]
    val corners = if (spot != null && !gone) arrangement.cornersOf(spot, rowsShown) else ALL_INNER
    val shape = rememberSegmentShape(corners, magnet)
    val menu = remember { EntryMenuState() }
    val touch = rememberPageTouch(list.operations)
    val moreLabel = stringResource(R.string.entry_more)
    val earlier = stringResource(R.string.favorite_move_earlier)
    val later = stringResource(R.string.favorite_move_later)
    SwipeableEntry(
        entry = entry,
        swipe = swipe,
        magnet = magnet,
        shape = shape,
        menu = menu,
        actions = actions,
        touch = touch,
        modifier = Modifier.graphicsLayer {
            alpha = record.show.alpha.value
            scaleX = record.show.scale.value
            scaleY = record.show.scale.value
        },
        // A favorite gliding into its place is the drag session's until it lands.
        swipeEnabled = visible && !session.isMoving(tile),
        // Only a tile in view is picked up, since only one in view has a finger followed on it; its
        // menu, which it opens as it is lifted, closes as it is dragged.
        gestures = Modifier.favoriteHold(grip.takeIf { visible }, onDragged = { menu.expanded = false }),
        menuShown = !gone,
    ) {
        FavoriteTile(
            // Kept with the tile, so one fading out still shows its name.
            names = rememberNames(entry, listed),
            shape = shape,
            lifted = session.isHeld(tile),
            raised = swipe.raised,
            // While another tile is in hand, a tap opens nothing.
            onClick = touch.unlessBusy { if (visible) actions.onOpen(entry) },
            onLongClick = touch.unlessBusy {
                if (grip.pickUp(touch, pressed = true)) {
                    onLift()
                    menu.expanded = true
                }
            },
            // Without a finger to drag with, the order changes a tile at a time, and a long press
            // opens the menu alone, as there is no finger to carry the tile.
            modifier = Modifier.semantics {
                onLongClick(moreLabel) {
                    menu.expanded = true
                    true
                }
                customActions = listOfNotNull(
                    CustomAccessibilityAction(earlier) { session.move(tile, -1); true }.takeIf { index > 0 },
                    CustomAccessibilityAction(later) { session.move(tile, 1); true }.takeIf { index in 0 until last },
                )
            },
        )
    }
}

private val ALL_INNER = SegmentCorners(topStart = false, topEnd = false, bottomStart = false, bottomEnd = false)

/**
 * One favorite as a tile: its icon, and its name over its kind, as [names] give them, in
 * the list item's own padding, colours, press shape and dragged look, with the avatar and title a
 * history row has. While [raised], held by a finger or flying off, it takes the raised elevation a
 * swiped row takes too. Its long press, [onLongClick], is the list item's own, as a row's is.
 */
@Composable
private fun FavoriteTile(
    names: ContentNames,
    shape: Shape,
    lifted: Boolean,
    raised: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ListItem(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier,
        interactionSource = rememberLiftedInteraction(lifted),
        verticalAlignment = Alignment.CenterVertically,
        leadingContent = { EntryAvatar(names.kind.icon, favorite = true) },
        supportingContent = { Text(stringResource(names.kind.label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        shapes = ListItemDefaults.shapes(shape = shape),
        colors = segmentColors(),
        elevation = entryElevation(raised),
    ) {
        // Only a name too long for a whole row comes to a second line.
        EntryTitle(names.tileTitle)
    }
}
