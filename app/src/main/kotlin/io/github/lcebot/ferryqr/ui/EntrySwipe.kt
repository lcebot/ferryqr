/*
 * The magnetic swipe of Android 16's notifications, after SystemUI's
 * MagneticNotificationRowManagerImpl, NotificationTargetsHelper and SwipeHelper.
 * Copyright (C) 2025 The Android Open Source Project. Licensed under the Apache License, Version 2.0:
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package io.github.lcebot.ferryqr.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.gestures.DraggableState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.util.VelocityTracker1D
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.lcebot.ferryqr.history.HistoryEntry
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sign
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Finger travel at which a pulled row comes loose from its neighbours and letting go acts at any
 * speed. Notifications come loose at 72dp; a little more keeps a swipe that only checks what is
 * behind a row from acting.
 */
internal val DETACH_AT = 80.dp

/**
 * Finger travel back under which a loose row rejoins its neighbours, as far below [DETACH_AT] as a
 * notification's 56dp is below its 72dp, so a finger resting near the point does not switch back
 * and forth.
 */
internal val ATTACH_AT = 64.dp

/** A release this fast decides a swipe of any length, as it dismisses a notification. */
internal val DISMISS_VELOCITY = 500.dp

/** A loose row let go starts flying off at least this fast, as a notification does. */
internal val MIN_DISMISS_VELOCITY = 2000.dp

/**
 * How many times its way out of the window an entry flying off is aimed, so it crosses the edge still
 * moving. A quarter past leaves in about a tenth of a second at about the speed it was let go,
 * keeping the pace of the spring without waiting for it to come to rest.
 */
internal const val FLY_PAST = 1.25f

/**
 * What an entry's swipe acts with, as the entry was last composed: the [entry], at [index] of
 * [group], whether right is toward the start, the [list] and [magnet] it pulls and leans with, the
 * [haptics] it plays, its thresholds in pixels, the springs it settles on, keeps up with the finger
 * on and fades what it shows behind the entry on, and what letting it go does. It flies off out of
 * [window] and on by [shadow] pixels, as [flyDistance] gives, and [leavesOnFavorite] keeps it gone
 * once a favorite swipe acts, as a favorite tile that leaves the favorites does. [containerFades]
 * tells who fades an entry its action takes away out at its last place, so it fades once: its
 * container, as the list fades a row that has left its items, or else the swipe, fading what it
 * shows behind the entry, as for a tile, which the tiles keep in place until the swipe hides it.
 */
internal class SwipeSetup(
    val entry: HistoryEntry,
    val group: Any,
    val index: Int,
    val rtl: Boolean,
    val list: MagneticList,
    val magnet: Magnet,
    val haptics: SwipeHaptics,
    val detachAt: Float,
    val attachAt: Float,
    val dismissVelocity: Float,
    val minDismissVelocity: Float,
    val settle: AnimationSpec<Float>,
    val quick: AnimationSpec<Float>,
    val fade: AnimationSpec<Float>,
    val window: WindowInfo,
    val shadow: Float,
    val onDelete: (HistoryEntry) -> Long,
    val onFavorite: (HistoryEntry, Boolean) -> Unit,
    val leavesOnFavorite: Boolean,
    val containerFades: Boolean,
)

/**
 * One entry's swipe, as a notification's: [shift] is where it is drawn apart from the finger,
 * following at half its pace, pulling the entries around it, until it comes loose at [DETACH_AT]
 * and follows the finger itself. A swipe toward the start deletes the entry, and one toward the
 * end makes it a favorite or stops it being one. It outlives the composition of its entry, as a
 * swipe let go finishes, or waits for undo, in the list's scope, so it acts with the [SwipeSetup]
 * its entry was last composed with.
 */
@Stable
internal class EntrySwipe {
    val shift = SpringFollower(Animatable(0f))
    private val shifts = listOf(shift)

    /** Steps [shift] while it follows the finger, so each move of the finger only sends it on. */
    private val loop = FollowerLoop { shifts }

    var pull by mutableStateOf<Pull?>(null)
        private set

    /** Let go to act, until the entry is back in place or gone. */
    var acting by mutableStateOf(false)
        private set

    /**
     * Whether the entry, taken away by its action, is hidden where it flew to, out of the window,
     * once it has faded out, until a finger or undo brings it back. Rows and tiles alike are then
     * not placed at all, so nothing of it is drawn or takes a touch, and a row composed again to
     * fly back shows nothing of it before it starts.
     */
    var hidden by mutableStateOf(false)
        private set

    /** How many compositions of the entry hold the swipe, from [attach] until [detach]. */
    private var compositions = 0

    /**
     * Whether its action has taken the entry away while its container fades it out, as
     * [SwipeSetup.containerFades] tells, until the container lets it go and the swipe hides it.
     */
    private var fadingOut = false

    /**
     * Whether the entry comes into view at once rather than fading in, as rows and tiles alike read
     * it: brought back by undo, its [presence] [Presence.Returning], it flies back into its place in
     * view, as one its swipe is acting on, flying off or back, is in view already.
     */
    fun showsAtOnce(presence: Presence): Boolean = presence == Presence.Returning || acting

    /**
     * Whether the swipe holds the entry apart from the rest, which keeps it drawn above them: under a
     * finger, settling, flying off or flying back.
     */
    val engaged: Boolean get() = pull != null || acting

    /**
     * Whether the entry takes its raised elevation: while a finger holds it and as it flies off, but
     * not as it heads home, let go to come back or brought back by undo. Its shadow then settles
     * while it is still [engaged], so the shadow is down before the entry stops being drawn above
     * its neighbours, as a favorite let go sets its dragged look down before it lands.
     */
    var raised by mutableStateOf(false)
        private set

    /** Where the entry is laid out, read only as it flies off, so the list moving it composes nothing. */
    var place: LayoutCoordinates? = null

    /**
     * How much of what the swipe shows behind the entry is in view: it fades out once an action
     * has taken the entry away, and fades in as undoing brings the entry flying back over it.
     */
    val backdrop = Animatable(1f)

    /**
     * What a favorite swipe will do, fixed when it starts, so an entry sliding back after the
     * change still shows the change it made rather than the opposite one.
     */
    var becomesFavorite by mutableStateOf(true)
        internal set

    /** Whether right is toward the start, as the entry was last composed. */
    var rtl by mutableStateOf(false)
        private set

    private var release: Job? = null

    /**
     * Holds the entry's lean at rest while a finger pulls it, since a pulled entry follows only its
     * own finger, until it is let go to come back or its composition leaves.
     */
    private var leanHold: Job? = null

    private val tracker = VelocityTracker1D(isDataDifferential = true)
    private lateinit var setup: SwipeSetup

    /** Takes the finger's horizontal travel, for [entrySwipe] to hand it. */
    val draggable: DraggableState = DraggableState { delta -> move(delta) }

    val direction by derivedStateOf {
        val x = shift.value.value
        when {
            x == 0f -> SwipeToDismissBoxValue.Settled
            (x > 0f) != rtl -> SwipeToDismissBoxValue.StartToEnd
            else -> SwipeToDismissBoxValue.EndToStart
        }
    }

    val armed: Boolean get() = pull?.phase == PullPhase.Detached || acting

    /** The pull a finger holds the entry by: none once it is let go, nor for a drag the page refused. */
    private val holding: Pull? get() = pull?.takeIf { it.phase != PullPhase.Released }

    /** Takes what the swipe acts with, from the composition of its entry once that is kept. */
    fun configure(setup: SwipeSetup) {
        this.setup = setup
        // A row deleted above one still held moves it up a place, and its neighbours with it.
        pull?.index = setup.index
        rtl = setup.rtl
    }

    /**
     * Takes the entry up under a finger, which an entry caught while it moves is swiped on from where
     * it is. The new pull is taken up at once, before what moves the entry has stopped, so a finger
     * lifting straight away lets go of it rather than finding none and leaving it pulled.
     */
    fun start() {
        val setup = this.setup
        val list = setup.list
        val magnet = setup.magnet
        release?.cancel()
        // One caught waiting for its turn to fly back, or on its way, is the finger's from here.
        list.departures.caught(setup.entry.text, this)
        list.scope.launch { backdrop.snapTo(1f) }
        acting = false
        hidden = false
        fadingOut = false
        raised = true
        shift.value.updateBounds(null, null)
        tracker.resetTracking()
        val leaning = magnet.lean.value.value
        val moving = shift.value.velocity
        val from = shift.value.value + leaning
        // An attached entry shows a share of the finger's travel and a loose one all of it, so the
        // finger's travel that shows the entry where it is depends on which it is taken as: attached
        // while it shows less than an attached entry can, loose beyond that.
        val loose = abs(from) >= PULLED_SHARE * setup.detachAt
        val swiped = Pull(setup.entry.text, setup.group, setup.index, rtl).apply {
            finger = if (loose) from else from / PULLED_SHARE
            if (loose) phase = PullPhase.Detached
        }
        // The pull of a release caught before it settled gives way to the new one at once, so the
        // entry never pulls its neighbours twice.
        pull?.let { list.pulls.remove(it) }
        pull = swiped
        list.pulls.add(swiped)
        // Taken up from where it shows, so it stays under the finger: what it leans with the pulls of
        // other fingers becomes its own shift, and its lean is held at rest until it is let go, since
        // a pulled entry follows only its own finger. The lean is held from here on, so the new pull
        // does not move it, and the shift is held until it has taken the lean over, which may wait
        // for a release still running to stop; meanwhile the finger's travel is only kept, and the
        // shift follows it from there. The lean and what the swipe shows behind the entry go straight
        // after the shift, so no frame shows one moved without the others: the backdrop starts where
        // the new pull has it rather than springing there from where the other fingers had it.
        leanHold?.cancel()
        leanHold = list.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            magnet.lean.drive(magnet.loop) {
                shift.drive<Unit>(loop) {
                    if (from != 0f) shift.animateWith(setup.quick, moving) else shift.stopAnimating()
                    if (leaning != 0f) snapTo(from)
                }
                snapTo(0f)
                magnet.ownPose(swiped)?.let { magnet.backdrop.snapTo(it.backdrop) }
                awaitCancellation()
            }
        }
    }

    /** Moves the finger holding the entry on by [delta], coming loose or rejoining as it crosses the thresholds. */
    private fun move(delta: Float) {
        val swiped = holding ?: return
        tracker.addDataPoint(SystemClock.uptimeMillis(), delta)
        swiped.finger += delta
        val travel = abs(swiped.finger)
        when (swiped.phase) {
            PullPhase.Pulling ->
                if (travel >= setup.detachAt) {
                    swiped.phase = PullPhase.Detached
                    setup.haptics.threshold()
                } else {
                    setup.haptics.pull(PULLED_SHARE * travel / setup.detachAt)
                }
            PullPhase.Detached ->
                if (travel <= setup.attachAt) {
                    swiped.phase = PullPhase.Pulling
                    setup.haptics.threshold()
                }
            PullPhase.Released -> Unit
        }
    }

    /**
     * Moves [shift] after the finger of [swiped] while it holds the entry, thrown on at the finger's
     * speed as the entry comes loose and back as it rejoins.
     */
    suspend fun follow(swiped: Pull) {
        coroutineScope {
            launch { loop.run() }
            var phase = swiped.phase
            snapshotFlow { swiped.phase to swiped.finger }.collect { (now, finger) ->
                // Let go, the release moves the entry, which holds the shift meanwhile.
                if (now == PullPhase.Released) return@collect
                if (now != phase) {
                    // Coming loose throws the entry on at the finger's speed; rejoining throws it back.
                    val speed = abs(tracker.calculateVelocity()) * sign(finger)
                    if (now == PullPhase.Detached) shift.animateWith(setup.quick, speed) else shift.animateWith(setup.quick, -speed)
                    phase = now
                }
                loop.aim(shift, if (now == PullPhase.Detached) finger else PULLED_SHARE * finger)
            }
        }
    }

    /**
     * Lets the entry go at [velocity]. Let go to act, it flies off toward the side it was swiped to,
     * aimed past the window's edge on that side and stopped once it has left, as [flyDistance] gives,
     * so the action follows at once. A favorite swipe slides it back once done, unless
     * [SwipeSetup.leavesOnFavorite]. A delete swipe leaves the swipe with the list's departures,
     * under the undo session the deletion gives, while undoing can bring the entry back. A drag the
     * page refused holds no pull, so its end lets nothing go.
     */
    fun stop(velocity: Float) {
        val swiped = holding ?: return
        val detached = swiped.phase == PullPhase.Detached
        val side = sign(swiped.finger)
        val fast = abs(velocity) >= setup.dismissVelocity
        // A loose entry acts unless flung back; an attached one only when flung on.
        val acts = side != 0f && if (detached) !(fast && sign(velocity) != side) else fast && sign(velocity) == side
        letGo(swiped, velocity, acts)
    }

    /**
     * Lets the entry held by a finger go back into its place without acting, as when its swipe is
     * taken away while the finger is still down, which is no choice of the finger's.
     */
    fun settle() {
        val swiped = holding ?: return
        letGo(swiped, 0f, acts = false)
    }

    /** Lets [swiped] go at [flung], the finger's velocity, to act when [acts], as [stop] tells. */
    private fun letGo(swiped: Pull, flung: Float, acts: Boolean) {
        val list = setup.list
        val detached = swiped.phase == PullPhase.Detached
        val side = sign(swiped.finger)
        swiped.releaseVelocity = flung
        swiped.dismissing = acts
        swiped.phase = PullPhase.Released
        // Heading home, it sets its raised look down at once, and stays above its neighbours until
        // it is back.
        if (!acts) raised = false
        // From here the release moves the entry, so it takes the shift over at once, before the
        // spring that followed the finger can step it again.
        release = list.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                shift.drive<Unit>(loop) {
                    if (acts) {
                        if (!detached) setup.haptics.threshold()
                        acting = true
                        val speed = if (detached) max(setup.minDismissVelocity, abs(flung)) else abs(flung)
                        // Aimed past where it has left and stopped there, so the action follows at
                        // once rather than once the spring has come to rest there.
                        val edge = flyDistance(place, side, setup.window, setup.shadow)
                        if (edge > 0f) updateBounds(-edge, edge)
                        animateTo(side * edge * FLY_PAST, setup.settle, side * speed)
                        // Gone, the entry lets go of its neighbours as it acts, so they settle back at
                        // once rather than once what the swipe showed behind it has faded, and the
                        // rows the action moves are not taken for its neighbours meanwhile.
                        list.pulls.remove(swiped)
                        val entry = setup.entry
                        if ((side > 0f) != rtl) {
                            setup.onFavorite(entry, !entry.favorite)
                            if (!setup.leavesOnFavorite) {
                                raised = false
                                rejoin()
                                animateTo(0f, setup.settle)
                                acting = false
                            } else {
                                vanish()
                            }
                        } else {
                            list.departures.depart(entry.text, this@EntrySwipe, setup.onDelete(entry))
                            vanish()
                        }
                    } else {
                        rejoin()
                        animateTo(0f, setup.settle, flung)
                    }
                }
            } finally {
                list.pulls.remove(swiped)
                if (pull === swiped) {
                    pull = null
                    // Let go, it leans with the other fingers again, from rest.
                    leanHold?.cancel()
                }
            }
        }
    }

    /**
     * Lets the entry coming back into its place lean with the other fingers again as it comes, from
     * the rest its own pull held its lean at, so it ends where they have it, together with its shift
     * ending at rest, rather than reaching its place first and then leaning out to them.
     */
    private fun rejoin() {
        setup.magnet.lean.animateWith(setup.settle, 0f)
        leanHold?.cancel()
    }

    /** A composition of the entry takes the swipe up, until it calls [detach]. */
    fun attach() {
        compositions++
    }

    /**
     * A composition of the entry lets the swipe go. An entry it leaves under a finger leans with the
     * other fingers again. Once no composition holds it, one its container was fading out has gone,
     * so the swipe hides it, as it hides one it has faded itself.
     */
    fun detach() {
        leanHold?.cancel()
        compositions--
        if (compositions == 0 && fadingOut) {
            fadingOut = false
            hidden = true
        }
    }

    /**
     * Takes the entry its action has taken away, already out of the window, from view, fading it out
     * once at its last place. A container that fades it itself, as [SwipeSetup.containerFades] tells,
     * does so as it lets the entry go, so what the swipe shows behind it stays in view until then and
     * the entry is [hidden] once it has gone; one already gone is hidden at once. Otherwise what the
     * swipe showed behind the entry fades, and the entry is then [hidden] where it is.
     */
    private suspend fun vanish() {
        if (setup.containerFades) {
            if (compositions == 0) hidden = true else fadingOut = true
            return
        }
        backdrop.animateTo(0f, setup.fade)
        hidden = true
    }

    /**
     * Brings an entry that flew off back into its place, as when its deletion is undone, returning
     * once it is there and what the swipe showed behind it has faded back in. It comes back without
     * its raised look, as an entry let go to come back does. What the swipe shows behind it is out of
     * view before the entry shows again, as a row its container faded out left it in view.
     */
    suspend fun comeBack() {
        release?.cancel()
        fadingOut = false
        backdrop.snapTo(0f)
        hidden = false
        raised = false
        coroutineScope {
            launch { backdrop.animateTo(1f, setup.fade) }
            shift.drive(loop) {
                updateBounds(null, null)
                animateTo(0f, setup.settle)
            }
            acting = false
        }
    }
}

/**
 * The swipe of [entry], at [index] of [group] in [list], leaning [magnet]'s neighbours. Let go to
 * act, it flies off out of the window toward the side it was swiped to, as [EntrySwipe.stop] tells.
 * Its container, the list for a row and the tiles for a tile, takes [swipe] up for it from the
 * list's departures, which hand an entry composed again after it left the swipe it left with, so its
 * placement can read how it shows, and tells through [containerFades] whether it fades the entry out
 * itself once the entry is taken away. Brought back by undo, the entry flies back into its place in
 * its turn, once it is [listed] again rather than only composed while it leaves.
 */
@Composable
internal fun rememberEntrySwipe(
    entry: HistoryEntry,
    group: Any,
    index: Int,
    list: MagneticList,
    magnet: Magnet,
    onDelete: (HistoryEntry) -> Long,
    onFavorite: (HistoryEntry, Boolean) -> Unit,
    swipe: EntrySwipe,
    containerFades: Boolean,
    leavesOnFavorite: Boolean = false,
    listed: Boolean = true,
): EntrySwipe {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val swipeHaptics = remember(list) { list.haptics(context, haptics) }
    val density = LocalDensity.current
    val motion = MaterialTheme.motionScheme
    val setup = SwipeSetup(
        entry = entry,
        group = group,
        index = index,
        rtl = LocalLayoutDirection.current == LayoutDirection.Rtl,
        list = list,
        magnet = magnet,
        haptics = swipeHaptics,
        detachAt = with(density) { DETACH_AT.toPx() },
        attachAt = with(density) { ATTACH_AT.toPx() },
        dismissVelocity = with(density) { DISMISS_VELOCITY.toPx() },
        minDismissVelocity = with(density) { MIN_DISMISS_VELOCITY.toPx() },
        settle = motion.defaultSpatialSpec<Float>(),
        // Coming loose, rejoining and being caught are short moves to keep up with the finger.
        quick = motion.fastSpatialSpec<Float>(),
        fade = motion.defaultEffectsSpec<Float>(),
        window = LocalWindowInfo.current,
        shadow = with(density) { RAISED_ELEVATION.toPx() },
        onDelete = onDelete,
        onFavorite = onFavorite,
        leavesOnFavorite = leavesOnFavorite,
        containerFades = containerFades,
    )
    // Handed to the swipe once the composition it comes from is kept, never while it is composed.
    SideEffect { swipe.configure(setup) }

    LaunchedEffect(swipe.pull) {
        swipe.pull?.let { swipe.follow(it) }
    }
    DisposableEffect(list) {
        swipe.attach()
        onDispose {
            swipe.pull?.let { list.pulls.remove(it) }
            swipe.detach()
        }
    }
    // An entry swiped away and brought back by undo flies back from where it went, whether it is
    // composed again for that or was still composed, as a row still fading out is.
    val back = listed && list.departures.presenceOf(entry.text) == Presence.Returning
    LaunchedEffect(back) {
        if (back) list.departures.returnInTurn(entry.text, swipe)
    }
    LaunchedEffect(swipe.direction, entry.favorite) {
        if (swipe.direction == SwipeToDismissBoxValue.Settled) swipe.becomesFavorite = !entry.favorite
    }
    return swipe
}

/**
 * Lets [swipe] follow horizontal drags; [enabled] is false where the entry takes no swipes, which
 * changes only with the entry's own state. A drag that starts turns [touch], the entry's, into a
 * swipe, while the page's operations let it, as [PageTouch.maySwipe] tells. The rules are weighed
 * as the drag starts, the moment its finger crosses the touch slop, so a touch elsewhere on the page
 * composes no entry again; a drag refused there takes up no pull, so it moves nothing and its end
 * lets nothing go. A swipe disabled while a finger holds it, as when the favorites are put in their
 * mode for reordering or a held tile is folded away, settles back rather than acting: the drag stops
 * as though the finger had let go, through the callback given with the disabling, which this tells
 * from a release.
 */
internal fun Modifier.entrySwipe(swipe: EntrySwipe, touch: PageTouch, enabled: Boolean = true): Modifier = onPlaced { swipe.place = it }
    .draggable(
        swipe.draggable,
        Orientation.Horizontal,
        enabled = enabled,
        onDragStarted = {
            if (touch.maySwipe) {
                touch.turn(Operation.Swipe)
                swipe.start()
            }
        },
        onDragStopped = { velocity -> if (enabled) swipe.stop(velocity) else swipe.settle() },
    )
