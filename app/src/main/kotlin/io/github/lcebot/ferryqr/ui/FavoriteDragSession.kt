package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The favorites' contents in the order they are shown, which a drag moves on ahead of the history
 * until the order it reaches is kept and the history is read again.
 */
@Stable
internal class FavoriteOrder private constructor(private val keys: SnapshotStateList<String>) : List<String> by keys {
    constructor() : this(mutableStateListOf())

    /** Whether the order is [order] already. */
    fun isSameAs(order: List<String>): Boolean = keys.size == order.size && keys.indices.all { keys[it] == order[it] }

    fun reset(order: List<String>) {
        keys.clear()
        keys.addAll(order)
    }

    /** Moves [key] to [to]; false when it is not there, [to] is outside the order, or it is already there. */
    fun move(key: String, to: Int): Boolean {
        val from = keys.indexOf(key)
        if (from < 0 || to !in keys.indices || to == from) return false
        keys.add(to, keys.removeAt(from))
        return true
    }
}

/**
 * [order] brought in line with [current], the favorites' contents as the history holds them: one
 * added meanwhile, as from a row below, joins at the top, where it would go anyway, and one removed
 * leaves. Worked out where the favorites are composed, so a change to them shows in the same frame
 * as the rest of the history.
 */
internal fun syncOrder(order: List<String>, current: List<String>): List<String> {
    val present = current.toHashSet()
    val known = order.toHashSet()
    return current.filter { it !in known } + order.filter { it in present }
}

/**
 * Where a step of the favorite in hand takes it: [to], its place in the order, and [shift], how far
 * that moves the place it is drawn from, which comes off where it is drawn, so it stays under the
 * finger. [passed] gives, by content, how far the step moves the places other favorites are drawn
 * from, in a layout that draws each favorite from its place; a favorite gliding into its place takes
 * that off where it is drawn too, so it glides on from where it is rather than jumping with its place.
 */
internal class HeldMove(val to: Int, val shift: Offset = Offset.Zero, val passed: Map<String, Offset> = emptyMap())

/**
 * One way the favorites are shown, as rows of the list or as tiles, as it moves a favorite. Where a
 * favorite is drawn is a rect in the layout's own measure: for a row, how far it is drawn from its
 * place in the list, and for a tile, where it is drawn among the tiles.
 */
internal interface FavoriteDragLayout {
    /** Where [key] is drawn in its place among [order], or null where it has none. */
    fun place(key: String, order: List<String>): Rect?

    /**
     * Where [key] is drawn while it is neither in hand nor gliding into its place, as while it
     * slides to a new one, or null where the layout keeps no such position.
     */
    fun drawnAt(key: String): Rect?

    /** [key] has been picked up, [fresh] unless it was caught gliding into its place. */
    fun pickedUp(key: String, fresh: Boolean)

    /**
     * Where [key], drawn at [at] and held [grab] from its top-left, goes among [order] for where it
     * is held, or null where it stays.
     */
    fun hover(key: String, at: Rect, grab: Offset, order: List<String>): HeldMove?

    /**
     * Where [key], drawn at [at], is and how far the favorites of [order] reach past the edges of the
     * list laid out as [info], whose bottom is [bottom].
     */
    fun reach(key: String, at: Rect, order: List<String>, info: LazyListLayoutInfo, bottom: Float): HeldReach?
}

/**
 * Moving the favorites on the history page, as rows of the list or as tiles, which each give only a
 * [FavoriteDragLayout]. It holds the order they are shown in, which the page hands it as composed
 * through [shown] and a drag moves on ahead of the history, the favorite in hand, and each favorite
 * gliding into its place once let go. Every order reached is kept through [commit]: a drag's as it
 * ends, and a move for screen readers at once. Favorites glide into their places in [scope], the
 * page's, so a favorite whose row or tiles leave the view meanwhile still lands, and each glides on
 * its own, so one picked up while another lands leaves that one to land from where it is. A gliding
 * favorite follows its place as a later move changes the order, so it lands wherever its place is by then.
 * A favorite in hand is a drag in progress among the page's operations through the touch holding
 * it; a glide is not, as a swipe's release is not, so the page takes other touches meanwhile and a
 * gliding favorite may be caught again.
 */
@Stable
internal class FavoriteDragSession(
    private val scope: CoroutineScope,
    private val haptics: Haptics,
    private val commit: (List<String>) -> Unit,
) {
    /** The favorites' contents in the order shown. */
    val order = FavoriteOrder()

    /** Whether the list's rows are in their mode for moving the favorites; tiles are dragged straight away. */
    var active by mutableStateOf(false)
        private set

    /** The favorite in hand, or null. */
    var hand by mutableStateOf<String?>(null)
        private set

    /** Whether the favorite in hand has moved far enough to be dragged rather than only held. */
    var moved by mutableStateOf(false)
        private set

    /** The favorite last picked up, whose landing place the drop zone marks, kept while the zone fades after it is set down. */
    var marked by mutableStateOf<String?>(null)
        private set

    /**
     * Where each favorite in hand or gliding into its place is drawn. The map changes only as one is
     * picked up or lands, so what reads only which favorites move is not composed again on every frame.
     */
    private val moving = mutableStateMapOf<String, MutableState<Rect>>()

    /** The glide of each favorite let go and not yet in its place. */
    private val settles = HashMap<String, Glide>()

    /** The layout the favorite in hand is moved in. */
    private var layout: FavoriteDragLayout? = null
    private var grab = Offset.Zero
    private var travel = Offset.Zero

    /** Whether the favorite in hand was caught on its way into place, so it glides home even unmoved. */
    private var caught = false

    /** The order last kept, so a drag that moved nothing keeps nothing. */
    private var kept: List<String> = emptyList()

    /** Whether the favorites follow [order] rather than the history: while the list's mode is on, or any favorite moves. */
    val engaged: Boolean get() = active || moving.isNotEmpty()

    /**
     * Whether a favorite may be picked up by [touch], as a row or a tile: only while nothing else on
     * the page is in progress, so a second finger takes nothing over from a favorite in hand, and a
     * favorite picked up mid-swipe never leaves the swipe going on, and acting, under it.
     */
    fun canPickUp(touch: PageTouch): Boolean = touch.mayAct()

    /** Whether [key] is in hand or gliding into its place. */
    fun isMoving(key: String): Boolean = key in moving

    /**
     * Whether [key] is in hand, which a row and a tile alike show with the dragged look of the
     * expressive list's reorder tokens, set down as the finger lets go while it glides into place.
     */
    fun isHeld(key: String): Boolean = hand == key

    /** Where [key] is drawn while it is in hand or gliding into its place, in its layout's measure. */
    fun positionOf(key: String): Rect? = moving[key]?.value

    /** Whether the drop zone of [layout] shows: once the favorite in hand there has moved, until it is let go. */
    fun zoneShown(layout: FavoriteDragLayout): Boolean = hand != null && moved && this.layout === layout

    /** The favorite held and being dragged, which the list scrolls for, or null. */
    val held: String? get() = hand?.takeIf { moved }

    /** Where the favorite in hand is and how far the favorites reach past the edges of the list, whose bottom is [bottom]. */
    fun reach(info: LazyListLayoutInfo, bottom: Float): HeldReach? {
        val key = hand ?: return null
        val at = positionOf(key) ?: return null
        return layout?.reach(key, at, order, info, bottom)
    }

    /**
     * Takes [order], the favorites' contents in the order the page last composed them, which every
     * move after it starts from. A favorite drawn apart from its place with neither a finger nor a
     * glide to bring it back, as when its glide was cut off before it began, is let go.
     */
    fun shown(order: List<String>) {
        if (!this.order.isSameAs(order)) this.order.reset(order)
        moving.keys.filter { it != hand && settles[it]?.job?.isActive != true }.forEach {
            land(it)
            settles.remove(it)
        }
    }

    /** Turns on the list's mode for moving the favorites. */
    fun start() {
        if (!engaged) kept = order.toList()
        active = true
    }

    /**
     * Turns the list's mode off, keeping the order reached. A favorite still in hand is let go as a
     * finger lifting lets it go, gliding into its place on [spec], since the mode ending cuts off the
     * gesture holding it; that gesture then finds nothing in hand to let go. Every finished move is
     * kept already.
     */
    fun finish(spec: FiniteAnimationSpec<Rect>) {
        hand?.let { drop(it, spec) }
        keep()
        active = false
    }

    /**
     * Picks up [key] in [layout], held [grab] from the top-left of where it is drawn, or says it is
     * refused: while a favorite is in hand, a second finger on another takes nothing over. One caught
     * on its way into place goes on from where it is, as does one caught sliding to a new place, and
     * any other on its way lands meanwhile.
     */
    fun pickUp(key: String, layout: FavoriteDragLayout, grab: Offset = Offset.Zero): Boolean {
        if (hand != null) return false
        val at = positionOf(key) ?: layout.drawnAt(key) ?: layout.place(key, order) ?: return false
        val caughtAgain = key in moving
        settles.remove(key)?.job?.cancel()
        if (!engaged) kept = order.toList()
        if (key !in moving) moving[key] = mutableStateOf(at)
        this.layout = layout
        hand = key
        moved = false
        caught = caughtAgain
        travel = Offset.Zero
        this.grab = grab
        marked = key
        layout.pickedUp(key, fresh = !caughtAgain)
        return true
    }

    /** Moves the favorite in hand by [delta]; past [slop] it is being dragged. */
    fun drag(delta: Offset, slop: Float = 0f) {
        val key = hand ?: return
        val at = moving[key] ?: return
        at.value = at.value.translate(delta)
        travel += delta
        if (!moved && travel.getDistance() > slop) moved = true
        if (moved) follow(key)
    }

    /** The list scrolled the favorites by [distance] under the finger, which stays where it is. */
    fun onScrolled(distance: Float) {
        val key = hand ?: return
        val at = moving[key] ?: return
        at.value = at.value.translate(0f, distance)
        follow(key)
    }

    /** Moves the favorite in hand into the place its layout finds it held over. */
    private fun follow(key: String) {
        val at = moving[key] ?: return
        val step = layout?.hover(key, at.value, grab, order) ?: return
        if (!order.move(key, step.to)) return
        at.value = at.value.translate(-step.shift)
        step.passed.forEach { (other, shift) ->
            val glide = settles[other] ?: return@forEach
            glide.moved += shift
            moving[other]?.let { it.value = it.value.translate(-shift) }
        }
        haptics.step()
    }

    /**
     * Lets go of [key], if it is in hand. One only held stays where it is; one dragged, or caught on
     * its way, has the order reached kept at once, so leaving the page meanwhile loses nothing, and
     * glides into its place on [spec].
     */
    fun drop(key: String, spec: FiniteAnimationSpec<Rect>) {
        if (hand != key) return
        hand = null
        val at = moving[key] ?: return
        if (!moved && !caught) {
            land(key)
            return
        }
        keep()
        val layout = this.layout
        val glide = Glide()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (layout != null) settle(key, at, layout, glide, spec)
            } finally {
                // A favorite caught again meanwhile belongs to the finger or a later glide, which sets it down.
                if (settles[key] === glide) {
                    settles.remove(key)
                    land(key)
                }
            }
        }
        glide.job = job
        settles[key] = glide
        job.start()
    }

    /**
     * Moves [key], drawn at [at], into its place in [layout] on [spec], one frame at a time. The place
     * is asked for again on every frame, so as a later drag rearranges the favorites, the favorite
     * glides on toward wherever its place has moved, on the same spring and at the speed it has. The
     * spring runs in the measure the place was in when it was let go, which [glide] says how far the
     * place has moved from since, so a place that moves under the favorite does not move it.
     */
    private suspend fun settle(key: String, at: MutableState<Rect>, layout: FavoriteDragLayout, glide: Glide, spec: FiniteAnimationSpec<Rect>) {
        val follower = SpringFollower(Animatable(at.value, Rect.VectorConverter))
        follower.animateWith(spec)
        do {
            val home = layout.place(key, order) ?: return
            follower.aim(home.translate(glide.moved))
            val going = follower.step(withFrameNanos { it })
            at.value = follower.value.value.translate(-glide.moved)
        } while (going)
    }

    /**
     * Moves [key] [by] places in the order and keeps the new order at once, for screen readers, which
     * move a favorite a place at a time with no drop to wait for.
     */
    fun move(key: String, by: Int) {
        if (!order.move(key, order.indexOf(key) + by)) return
        haptics.step()
        kept = order.toList()
        commit(kept)
    }

    /**
     * A favorite let go and gliding into its place: its [job], and how far the place it is drawn from
     * has [moved] since it was let go, in a layout that draws each favorite from its place.
     */
    private class Glide {
        var job: Job? = null
        var moved = Offset.Zero
    }

    /** Takes [key] out of the favorites in hand or gliding. */
    private fun land(key: String) {
        moving.remove(key)
    }

    /** Keeps the order reached, unless it is kept already. */
    private fun keep() {
        val reached = order.toList()
        if (reached == kept) return
        kept = reached
        commit(reached)
    }
}

/**
 * What picks up the favorite [key] of [session], as a row or a tile, in [layout], and sets it down
 * gliding on the spec [settleSpec] gives then. Each favorite keeps one for as long as its row or
 * tile is composed, as [rememberFavoriteGrip] keeps it, so one whose pick-up has not changed is
 * given the same one and is not composed again. A favorite [alongList] moves only down the list, as
 * a row, which passes its neighbours by its middle, so neither the finger's sideways travel nor
 * where it holds the row bears on it.
 */
@Stable
internal class FavoriteGrip(
    private val key: String,
    private val session: FavoriteDragSession,
    private val layout: FavoriteDragLayout,
    private val alongList: Boolean,
    private val settleSpec: () -> FiniteAnimationSpec<Rect>,
) {
    /**
     * Picks the favorite up by [touch], held [grab] from the top-left of where it is drawn, turning
     * the touch into a drag, or says it is refused, as [FavoriteDragSession.canPickUp] tells for the
     * touch and [FavoriteDragSession.pickUp] tells.
     */
    fun pickUp(touch: PageTouch, grab: Offset): Boolean {
        val picked = session.canPickUp(touch) && session.pickUp(key, layout, if (alongList) Offset.Zero else grab)
        if (picked) touch.turn(Operation.Drag)
        return picked
    }

    /** Moves the favorite in hand by [amount], dragged once past [slop]; true for the step that starts dragging it. */
    fun drag(amount: Offset, slop: Float): Boolean {
        val before = session.moved
        session.drag(if (alongList) Offset(0f, amount.y) else amount, slop)
        return !before && session.moved
    }

    fun drop() = session.drop(key, settleSpec())
}

/**
 * The [FavoriteGrip] of the favorite [key] of [session] in [layout], kept for as long as the row or
 * tile that calls this is composed, so it goes with that row or tile and needs no pruning. It sets
 * the favorite down on the spec [settle] gives as it is let go, the latest one composed.
 */
@Composable
internal fun rememberFavoriteGrip(
    key: String,
    session: FavoriteDragSession,
    layout: FavoriteDragLayout,
    alongList: Boolean,
    settle: () -> FiniteAnimationSpec<Rect>,
): FavoriteGrip {
    val spec by rememberUpdatedState(settle)
    return remember(key, session, layout, alongList) { FavoriteGrip(key, session, layout, alongList) { spec() } }
}

/**
 * Picks up the favorite of [grip], a row or a tile, with this element's drags, after a long press
 * when [afterLongPress] and at once otherwise, as on a row's handle; with no [grip], nothing is
 * picked up here. It is picked up by [touch], the touch of its row or tile, only while that may act
 * among the page's operations. A long press picked up plays the long-press feedback a long-clickable control
 * would, and the handle the light step a drag past a place plays. [onLifted] runs as the favorite
 * is picked up and [onDragged] as it starts being dragged rather than only held. Only a drag whose
 * start picked the favorite up moves it and sets it down, so a second finger on another favorite
 * while one is held takes nothing over. The drag keeps what it picked up and always sets that down
 * as it ends, even when it is cut off, as when the mode it started in ends under the finger or the
 * row or tile leaves.
 */
@Composable
internal fun Modifier.favoritePickUp(
    grip: FavoriteGrip?,
    touch: PageTouch,
    afterLongPress: Boolean,
    onLifted: () -> Unit = {},
    onDragged: () -> Unit = {},
): Modifier {
    val haptics = rememberHaptics()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val lifted by rememberUpdatedState(onLifted)
    val dragged by rememberUpdatedState(onDragged)
    return pointerInput(grip, touch, afterLongPress, rtl) {
        if (grip == null) return@pointerInput
        var held = false
        // After a long press the finger rests where it pressed, so the favorite counts as dragged
        // once it moves past the touch slop; on the handle the detector has waited the slop out.
        val slop = if (afterLongPress) viewConfiguration.touchSlop else 0f
        val start: (Offset) -> Unit = { at ->
            // Places are laid out from the right in a right-to-left layout, so the finger is too.
            held = grip.pickUp(touch, if (rtl) Offset(size.width - at.x, at.y) else at)
            if (held) {
                if (afterLongPress) haptics.longPress() else haptics.step()
                lifted()
            }
        }
        val end: () -> Unit = {
            if (held) grip.drop()
            held = false
        }
        val move: (PointerInputChange, Offset) -> Unit = { change, amount ->
            change.consume()
            if (held && grip.drag(if (rtl) Offset(-amount.x, amount.y) else amount, slop)) dragged()
        }
        try {
            if (afterLongPress) {
                detectDragGesturesAfterLongPress(onDragStart = start, onDragEnd = end, onDragCancel = end, onDrag = move)
            } else {
                detectDragGestures(onDragStart = start, onDragEnd = end, onDragCancel = end, onDrag = move)
            }
        } finally {
            // Cut off, detectDragGestures says nothing, unlike the long-press detector, so what was
            // picked up is set down here.
            end()
        }
    }
}
