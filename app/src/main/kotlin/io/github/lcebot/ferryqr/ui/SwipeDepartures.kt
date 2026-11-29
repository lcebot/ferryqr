package io.github.lcebot.ferryqr.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.withFrameNanos
import io.github.lcebot.ferryqr.UndoState
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The entries swiped away and deleted, by content, from when the swipe acts until the undo session
 * that deleted them is undone or ends, each in one [Departure] state at a time. Undoing names those
 * it brings back, and each takes up its swipe again, whether it is composed again or was still
 * composed as it faded out, and flies back into its place from where it went, in [scope], the
 * list's. One brought back stays until it lands or a finger catches it, or else until a later
 * session ends, as one brought back out of view never comes into view to fly back. Rows and tiles
 * alike learn from it alone where an entry stands, through [presenceOf], and which swipe it takes
 * up, through [swipeFor].
 */
@Stable
internal class SwipeDepartures(private val scope: CoroutineScope) {
    private val departed = mutableStateMapOf<String, Departure>()

    /** Entries brought back and ready to fly back, gathered before any of them starts. */
    private val ready = ArrayList<Departure.Returning>()

    /**
     * Keeps [swipe], which has swiped the entry with content [key] away to delete it in the undo
     * session [session], while undoing can bring the entry back. Session 0, no session, holds no
     * deletion to undo, so the swipe is let go at once.
     */
    fun depart(key: String, swipe: EntrySwipe, session: Long) {
        if (session != 0L) departed[key] = Departure.Away(swipe, session)
    }

    /**
     * The swipe for the entry with content [key] to take up as it is composed: the one it flies back
     * with, from when undoing brings it back until it lands, or else a fresh one.
     */
    fun swipeFor(key: String): EntrySwipe = (departed[key] as? Departure.Returning)?.swipe ?: EntrySwipe()

    /** Where the entry with content [key] stands, as rows and tiles alike show it. */
    fun presenceOf(key: String): Presence = when (departed[key]) {
        null -> Presence.Normal
        is Departure.Away -> Presence.Away
        is Departure.Returning -> Presence.Returning
    }

    /**
     * Follows [undo], the view model's undo state, until cancelled. Each state is taken as it is
     * set when it is set on the main thread, rather than on the next dispatch, so an undo followed
     * at once by a new deletion is not lost behind it. Where one is missed all the same, the next
     * session lets go of what the one before left away.
     */
    suspend fun follow(undo: Flow<UndoState>) {
        withContext(Dispatchers.Main.immediate) { undo.collect { take(it) } }
    }

    private fun take(state: UndoState) {
        when (state) {
            // A newer session means no earlier one can be undone any more.
            is UndoState.Active -> departed.filterValues { it is Departure.Away && it.session < state.id }
                .keys.forEach { departed.remove(it) }
            // Each entry of the session undone flies back in the order it was deleted; one the
            // undo did not bring back, as content scanned again since, is let go.
            is UndoState.Restored -> departed.filterValues { it is Departure.Away && it.session == state.id }
                .forEach { (key, away) ->
                    val turn = state.texts.indexOf(key)
                    if (turn < 0) departed.remove(key) else departed[key] = Departure.Returning(key, away.swipe, away.session, turn)
                }
            // Sessions end in turn, so all that is left of an earlier one is the entries its undo
            // brought back. Those already on their way are left to land.
            is UndoState.Ended -> departed.filterValues { it.session <= state.id && (it as? Departure.Returning)?.job == null }
                .forEach { (key, departure) ->
                    departed.remove(key)
                    if (departure is Departure.Returning) ready.remove(departure)
                }
        }
    }

    /**
     * A finger has caught [swipe], of the entry with content [key], on its way back or waiting its
     * turn: the finger takes it from there, so its return is called off.
     */
    fun caught(key: String, swipe: EntrySwipe) {
        val back = departed[key] as? Departure.Returning ?: return
        if (back.swipe !== swipe) return
        departed.remove(key)
        ready.remove(back)
        back.job?.cancel()
    }

    /**
     * Flies [swipe], of the entry with content [key], back into its place in its turn. Every entry
     * an undo brings back rejoins the list in the same frame, their gaps opening together, so those
     * ready are gathered until the next frame. They then fly back in the order they were deleted,
     * the first at once, so its return overlaps the gaps opening, and each later one a little after
     * the one before, as [returnDelay] spaces them. An entry already on its way, or waiting for its
     * turn, is left to it.
     */
    fun returnInTurn(key: String, swipe: EntrySwipe) {
        val back = departed[key] as? Departure.Returning ?: return
        if (back.swipe !== swipe || back.job != null || back in ready) return
        ready += back
        if (ready.size > 1) return
        scope.launch {
            withFrameNanos {}
            val inTurn = ready.sortedBy { it.turn }
            ready.clear()
            inTurn.forEachIndexed { turn, returning ->
                returning.job = scope.launch {
                    try {
                        delay(returnDelay(turn))
                        returning.swipe.comeBack()
                    } finally {
                        if (departed[returning.key] === returning) departed.remove(returning.key)
                    }
                }
            }
        }
    }
}

/**
 * Where an entry stands with the swipes that take entries away: [Normal] in its place or on its own,
 * [Away] swiped away and deleted while undoing can bring it back, or [Returning], brought back by
 * undo and flying back into its place, or waiting its turn to, until it lands.
 */
internal enum class Presence { Normal, Away, Returning }

/** An entry swiped away and deleted: its [swipe], and the undo [session] that deleted it. */
private sealed interface Departure {
    val swipe: EntrySwipe
    val session: Long

    /** Out of sight where it flew to, while undoing can bring it back. */
    class Away(override val swipe: EntrySwipe, override val session: Long) : Departure

    /**
     * Brought back by undo, the entry with content [key], in its [turn] among those brought back
     * with it, until it lands. Its [job] waits for its turn and flies it back, once it is composed
     * to fly back.
     */
    class Returning(val key: String, override val swipe: EntrySwipe, override val session: Long, val turn: Int) : Departure {
        var job: Job? = null
    }
}

/**
 * How long after the first of the entries one undo brings back the second starts flying back: long
 * enough to read as following it, well short of the return itself.
 */
private const val RETURN_STAGGER_MS = 50f

/**
 * Each later wait between two returns lasts this share of the wait before it. The waits shrink, so
 * a long run of returns closes up rather than trailing behind, and however many there are, the
 * last starts within RETURN_STAGGER_MS / (1 - RETURN_STAGGER_DECAY) of the first, a quarter of a
 * second, while the first ones are still on their way, so the returns read as one.
 */
private const val RETURN_STAGGER_DECAY = 0.8f

/** How long after the first the return in [turn] starts, counting from 0 for the first, which starts at once. */
private fun returnDelay(turn: Int): Long =
    (RETURN_STAGGER_MS * (1f - RETURN_STAGGER_DECAY.pow(turn)) / (1f - RETURN_STAGGER_DECAY)).roundToLong()
