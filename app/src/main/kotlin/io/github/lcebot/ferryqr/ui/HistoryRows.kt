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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.history.HistoryEntry
import java.util.Date
import kotlin.math.roundToInt

/**
 * A row of the history list, at [index] of the [count] rows of [group], a day's or
 * [FAVORITES_GROUP], as it was composed there. The rows of a group lean and round with a pull in it,
 * as [rowRelation] relates them, and round their corners in pairs along their top and bottom edges,
 * so each follows only the corners at its start; a row takes the large corners along the group's
 * outline. A favorite row takes no swipe while [reordering]. A row swiped away to be deleted leaves
 * the list's items, and the list fades it out at its last place as the rows around it close the gap,
 * the only fade it takes; a row made a favorite or taken out of them slides back into its place, and
 * keeps its key or takes a new one as [HistoryItems] moves it.
 */
internal class ListContainer(
    key: String,
    override val group: Any,
    override val index: Int,
    count: Int,
    reordering: Boolean,
) : EntryContainer {
    private val place = Triple<Any, Any, Int>(key, group, index)
    override val nearestShare: Float get() = leanShare(1)
    override val rounds: Int get() = Corners.START
    override val corners = SegmentCorners(top = index == 0, bottom = index == count - 1)
    override val takesSwipes = !reordering
    override val listed: Boolean get() = true

    override fun relation(pull: Pull): Relation? = rowRelation(pull, place)

    override fun takesAway(action: SwipeAction): Boolean = action == SwipeAction.Delete

    override suspend fun onTakenAway(handle: EntryHandle) = handle.awaitLeft()
}

/**
 * One entry, drawn as [handle] gives it: a tap opens it, a long press opens its menu, a swipe toward
 * the start deletes it, and a swipe toward the end makes it a favorite or stops it being one. A
 * favorite swipe slides the row back once done. The swipe works as a notification's does: the row
 * follows the finger at half its pace, pulling the rows around it, until it comes loose at
 * [DETACH_AT] and follows the finger itself. A row swiped away and deleted leaves its swipe with the
 * list while undoing can bring it back, and brought back, it flies back into its place from where it
 * went in its turn, as a tile does. A favorite row is picked up through the handle's grip while
 * [reordering], the same row showing its handle meanwhile, so entering and leaving the mode moves
 * only what the handle changes; while reordering it neither opens nor swipes nor opens its menu, and
 * a long press anywhere on it or a drag on its handle picks it up, as in Android's own reorderable
 * lists. Its tap, long press, swipe and pick-up all belong to its touch among the page's operations,
 * which refuse each of them as they refuse a tile's. While in hand, it takes the dragged look of the
 * expressive list's reorder tokens. A row that becomes a favorite or stops being one changes its look
 * the same way, its time and avatar following it. [listed] gives the names the history lists show
 * the entry by.
 */
@Composable
internal fun EntryRow(
    handle: EntryHandle,
    listed: ContentNames?,
    modifier: Modifier = Modifier,
    reordering: Boolean = false,
) {
    val entry = handle.entry
    val actions = handle.actions
    val held = handle.grip
    val touch = handle.touch
    // Drawn above the rows around it while lifted, as a tile is above the tiles, so its raised
    // shadow falls over the row after it rather than under it until the shadow has settled.
    SwipeableEntry(handle, modifier.entryLayer(handle)) {
        EntryItem(
            entry,
            listed,
            handle.shape,
            onClick = touch.unlessBusy { if (!reordering) actions.onOpen(entry) },
            onLongClick = when {
                !reordering -> touch.unlessBusy { handle.menu.expanded = true }
                held != null -> touch.unlessBusy { held.pickUp(touch, pressed = true) }
                else -> null
            },
            interactionSource = handle.interactions,
            raised = handle.swipe.raised,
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
