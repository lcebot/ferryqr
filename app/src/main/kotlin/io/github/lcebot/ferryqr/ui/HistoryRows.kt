@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import android.text.format.DateFormat
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.history.HistoryEntry
import java.util.Date
import kotlin.math.roundToInt

/**
 * One entry: a tap opens it, a long press opens its menu, a swipe toward the start deletes it, and a
 * swipe toward the end makes it a favorite or stops it being one. A favorite swipe slides the row
 * back once done. The swipe works as a notification's does: the row follows the finger at half its
 * pace, pulling the rows around it, until it comes loose at [DETACH_AT] and follows the finger
 * itself. A row swiped away and deleted leaves its swipe with [list] while undoing can bring it
 * back, and brought back, it flies back into its place from where it went in its turn, as a tile
 * does, with [swipe], which the list takes up for it so its placement can read how it shows. A
 * favorite row is picked up through [grip] while [reordering], the same row showing its handle
 * meanwhile, so entering and leaving the mode moves only what the handle changes; while reordering
 * it neither opens nor swipes nor opens its menu, and a long press anywhere on it or a drag on its
 * handle picks it up, as in Android's own reorderable lists. Its tap, long press, swipe and pick-up
 * all belong to its touch among the operations of [list], which refuse each of them as they refuse
 * a tile's. While [lifted], it takes the dragged look of the expressive
 * list's reorder tokens. A row that becomes a favorite or stops being one changes its look the same
 * way, its time and avatar following it.
 */
@Composable
internal fun EntryRow(
    entry: HistoryEntry,
    listed: ContentNames?,
    group: Any,
    index: Int,
    count: Int,
    list: MagneticList,
    actions: EntryActions,
    session: FavoriteDragSession,
    swipe: EntrySwipe,
    modifier: Modifier = Modifier,
    reordering: Boolean = false,
    lifted: Boolean = false,
    grip: FavoriteGrip? = null,
) {
    val held = grip?.takeIf { reordering }
    val menu = remember { EntryMenuState() }
    val touch = rememberPageTouch(list.operations)
    val density = LocalDensity.current
    val magnet = rememberRowMagnet(list, entry.text, group, index, with(density) { DETACH_AT.toPx() })
    rememberEntrySwipe(
        entry = entry,
        group = group,
        index = index,
        list = list,
        magnet = magnet,
        onDelete = actions.onDelete,
        onFavorite = actions.onFavorite,
        swipe = swipe,
        // The list fades out a row that has left its items at its last place as the rows around it
        // close the gap, so that fade is the one a row swiped away takes.
        containerFades = true,
    )
    // What a swipe shows behind the row takes the row's own shape, rounding with it as it is pulled
    // and comes loose, so it matches the corners of the neighbours that round toward it.
    val shape = rememberSegmentShape(SegmentCorners(top = index == 0, bottom = index == count - 1), magnet)
    SwipeableEntry(
        entry = entry,
        swipe = swipe,
        magnet = magnet,
        shape = shape,
        menu = menu,
        actions = actions,
        touch = touch,
        // Drawn above the rows around it while lifted, as a tile is above the tiles, so its raised
        // shadow falls over the row after it rather than under it until the shadow has settled.
        modifier = modifier.zIndex(if (entryLifted(swipe, session, entry.text)) 1f else 0f),
        // A favorite gliding into its place is the drag session's until it lands, as a tile is.
        swipeEnabled = !reordering && !session.isMoving(entry.text),
        gestures = Modifier.favoriteHold(held),
    ) {
        EntryItem(
            entry,
            listed,
            shape,
            onClick = touch.unlessBusy { if (!reordering) actions.onOpen(entry) },
            onLongClick = when {
                !reordering -> touch.unlessBusy { menu.expanded = true }
                held != null -> touch.unlessBusy { held.pickUp(touch, pressed = true) }
                else -> null
            },
            interactionSource = rememberLiftedInteraction(lifted),
            raised = swipe.raised,
            reordering = reordering,
            grip = held,
            touch = touch,
        )
    }
}

/**
 * [listed] is the names the history lists show [entry] by. While [raised], held by a finger or flying
 * off, the row takes the raised elevation a swiped tile takes too. A favorite row shows its drag
 * handle at its end while [reordering], which picks it up by [touch] through [grip].
 */
@Composable
private fun EntryItem(
    entry: HistoryEntry,
    listed: ContentNames?,
    shape: Shape,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    interactionSource: MutableInteractionSource,
    raised: Boolean,
    reordering: Boolean,
    grip: FavoriteGrip?,
    touch: PageTouch,
) {
    val context = LocalContext.current
    val shown = rememberNames(entry, listed)
    val time = remember(entry.time) { DateFormat.getTimeFormat(context).format(Date(entry.time)) }
    // A favorite is kept for what it is rather than when it was scanned, so its trailing slot holds
    // only its drag handle, while the favorites are reordered, and the other entries' slot holds
    // their time. Every row keeps the slot whether anything shows in it or not: the list item puts
    // its gap before the slot whenever there is one, and a slot coming and going would open and
    // close that gap in one frame.
    val timePart = rememberSlotPart(!entry.favorite, "entry-time")
    val handle = rememberSlotPart(reordering, "reorder-handle")
    // While the slot is empty, the text reaches over the gap the slot keeps, so the row reads as one
    // without a trailing slot; as the time or the handle comes, the text gives the gap back as fast
    // as the slot grows, and takes it back as fast as the slot shrinks, so a title that wraps anew
    // does so beside the moving slot rather than in one frame. Measured here rather than padded in
    // composition, so the room changing on every frame lays the text out again without composing
    // the row again.
    val room = Modifier.layout { measurable, constraints ->
        val filled = (timePart.fraction + handle.fraction).coerceIn(0f, 1f)
        val reach = if (!constraints.hasBoundedWidth) 0 else (TRAILING_GAP * (1f - filled)).roundToPx()
        val placeable = measurable.measure(constraints.copy(maxWidth = constraints.maxWidth + reach))
        // Wider than its place by the reach, it runs on over the slot's gap, toward the end in either direction.
        layout(constraints.constrainWidth(placeable.width), placeable.height) { placeable.placeRelative(0, 0) }
    }
    Box {
        ListItem(
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = if (reordering) null else stringResource(R.string.entry_more),
            interactionSource = interactionSource,
            // Deliberately centred, as the settings rows are, against the list's rule that top-aligns
            // the icon, time and handle of a row three lines tall, which a title on two lines makes it.
            verticalAlignment = Alignment.CenterVertically,
            leadingContent = { EntryAvatar(shown.kind.icon, entry.favorite) },
            trailingContent = {
                // The time and the handle pass each other here only when a row becomes a favorite
                // while the favorites are reordered.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (timePart.present) {
                        Text(time, style = MaterialTheme.typography.labelMedium, modifier = Modifier.slotPart(timePart))
                    }
                    if (handle.present) DragHandle(grip, touch, handle)
                }
            },
            supportingContent = { Text(stringResource(shown.kind.label), modifier = room) },
            shapes = ListItemDefaults.shapes(shape = shape),
            colors = segmentColors(),
            elevation = entryElevation(raised),
        ) {
            Box(room) { EntryTitle(shown.rowTitle) }
        }
    }
}

/** The drag handle's glyph. */
private val HANDLE_SIZE = 24.dp

/** The gap the list item keeps before its trailing slot, its spacing between parts, 12dp. */
private val TRAILING_GAP = 12.dp

/** The touch area Material gives a control smaller than it. */
private val HANDLE_TOUCH = 48.dp

/**
 * How far one part of a row's trailing slot, its time or its drag handle, has come in: the
 * [fraction] of its own width it takes in the slot, on the fast spatial spring, its [alpha], on the
 * fast effects one, and whether it is [present] at all, shown or on its way in or out. Both run on
 * one transition, so they start and end together.
 */
private class SlotPart(fractionState: State<Float>, alphaState: State<Float>, val present: Boolean) {
    val fraction by fractionState
    val alpha by alphaState
}

/** A part of a row's trailing slot, shown while [shown], on the fast springs as a small part of the row. */
@Composable
private fun rememberSlotPart(shown: Boolean, label: String): SlotPart {
    val motion = MaterialTheme.motionScheme
    val transition = updateTransition(shown, label = label)
    val fraction = transition.animateFloat({ motion.fastSpatialSpec() }, label = "$label-width") { if (it) 1f else 0f }
    val alpha = transition.animateFloat({ motion.fastEffectsSpec() }, label = "$label-alpha") { if (it) 1f else 0f }
    return SlotPart(fraction, alpha, transition.currentState || transition.targetState)
}

/**
 * Lays a part of the trailing slot out as wide as [part] has come in, fading as it does. The part
 * keeps its own size at the slot's inner edge, so it slides in from the end as the text gives way.
 */
private fun Modifier.slotPart(part: SlotPart): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, maxWidth = Constraints.Infinity))
    val width = (placeable.width * part.fraction).roundToInt().coerceAtLeast(0)
    layout(constraints.constrainWidth(width), placeable.height) { placeable.placeRelative(0, 0) }
}.graphicsLayer { alpha = part.alpha }

/**
 * The drag handle, in the row's trailing slot, so it lifts with the row and takes the list item's
 * dragged colours as the row is picked up. Its touch area reaches past the glyph into the gap and
 * the row's end padding, as wide as Material's minimum, so a touch anywhere in it picks the row up
 * by [touch], the row's, through [grip], while there is one, not only one on the glyph.
 */
@Composable
private fun DragHandle(grip: FavoriteGrip?, touch: PageTouch, part: SlotPart) {
    Box(
        Modifier
            .slotPart(part)
            .layout { measurable, _ ->
                val glyph = HANDLE_SIZE.roundToPx()
                val touch = HANDLE_TOUCH.roundToPx()
                val placeable = measurable.measure(Constraints.fixed(touch, touch))
                val margin = (touch - glyph) / 2
                layout(glyph, glyph) { placeable.placeRelative(-margin, -margin) }
            }
            .favoriteHandle(grip, touch),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_drag_indicator),
            contentDescription = stringResource(R.string.favorite_drag),
            modifier = Modifier.size(HANDLE_SIZE),
        )
    }
}
