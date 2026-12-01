package io.github.lcebot.ferryqr.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/** What an operation in progress on the history page is, as [Operations] weighs it against the others. */
internal enum class Operation {
    /**
     * A finger down on an entry or on a section's control that has not turned into a swipe or a
     * drag. A long press stays a press until the finger lifts.
     */
    Press,

    /** An entry's swipe, from its drag start until its finger lifts; the release after it is none. */
    Swipe,

    /** A favorite in hand, until the finger holding it lifts; its glide into its place after is none. */
    Drag,

    /** The list dragged by a finger. */
    Scroll,
}

/**
 * The operations in progress on the history page, rows and tiles alike, and the one set of rules on
 * what may start beside them. While any operation is in progress every other one is refused, so
 * nothing opens, lifts or changes under an entry that is being swiped or moved; only a swipe may
 * start while every operation in progress is a swipe, so several fingers may each swipe an entry.
 * Each operation is held under a token of its own: a [PageTouch] for a finger on an entry or a
 * control, which a swipe or a pick-up turns into its kind, and the drag interaction for a scroll.
 */
@Stable
internal class Operations {
    private val running = mutableStateMapOf<Any, Operation>()

    fun begin(token: Any, operation: Operation) {
        running[token] = operation
    }

    /** [token] turns into [operation], as a press does into a swipe; one already ended stays ended. */
    fun turn(token: Any, operation: Operation) {
        if (token in running) running[token] = operation
    }

    fun end(token: Any) {
        running.remove(token)
    }

    /**
     * Whether the touch [own] may swipe its entry: once every other operation in progress is a
     * swipe. Weighed as the entry's drag starts; a swipe under way goes on whatever comes after it,
     * since what starts later is what the rules refuse.
     */
    fun maySwipe(own: Any): Boolean =
        running[own] == Operation.Swipe || running.all { (token, operation) -> token === own || operation == Operation.Swipe }

    /**
     * Whether the touch [own] may act, by a tap, a long press, a pick-up or a section's control:
     * only while no operation other than its own is in progress.
     */
    fun mayAct(own: Any): Boolean = running.keys.all { it === own }

    /**
     * Whether a finger may scroll the list: not while an entry is swiped or a favorite is in hand.
     * Every scroll starts as a press on whatever lies under its finger, so presses do not refuse it;
     * the scroll in progress refuses them instead.
     */
    fun mayScroll(): Boolean = running.values.none { it == Operation.Swipe || it == Operation.Drag }

    /** Holds each drag of [scrolls], the list's interactions, as a scroll in progress, until cancelled. */
    suspend fun follow(scrolls: InteractionSource) {
        val started = HashSet<DragInteraction.Start>()
        try {
            scrolls.interactions.collect { interaction ->
                when (interaction) {
                    is DragInteraction.Start -> {
                        started += interaction
                        begin(interaction, Operation.Scroll)
                    }
                    is DragInteraction.Stop -> {
                        started -= interaction.start
                        end(interaction.start)
                    }
                    is DragInteraction.Cancel -> {
                        started -= interaction.start
                        end(interaction.start)
                    }
                }
            }
        } finally {
            started.forEach { end(it) }
        }
    }
}

/**
 * The fingers on one entry or one section's control, as one operation of [operations], which
 * [trackTouch] begins as a press and ends as the last finger lifts.
 */
@Stable
internal class PageTouch(private val operations: Operations) {
    /**
     * Whether the touch has turned into something other than a press since its first finger went
     * down. Its fingers lifting then end that swipe or drag rather than tap: the touch ends as the
     * last finger lifts, before the tap would land, so the rules alone would let the tap through.
     */
    private var turned = false

    /** The touch turns into [operation], as its entry's swipe starts or its favorite is picked up. */
    fun turn(operation: Operation) {
        turned = true
        operations.turn(this, operation)
    }

    /** Whether the touch may swipe its entry, as [Operations.maySwipe] tells. */
    val maySwipe: Boolean get() = operations.maySwipe(this)

    /** Whether the touch may act, as [Operations.mayAct] tells. */
    fun mayAct(): Boolean = operations.mayAct(this)

    /**
     * [action] for a tap or a long press, an entry's or a section control's, done only while the
     * touch [may act][mayAct] and has stayed a press. Read as the tap lands rather than as it begins,
     * so a press that came first is refused too once something else has started, and a long press
     * that picked a favorite up is let go without opening it. The press still ripples and vibrates
     * as any does; only what it would do is left undone.
     */
    fun unlessBusy(action: () -> Unit): () -> Unit = { if (!turned && mayAct()) action() }

    fun down() {
        turned = false
        operations.begin(this, Operation.Press)
    }

    fun up() = operations.end(this)
}

@Composable
internal fun rememberPageTouch(operations: Operations): PageTouch = remember(operations) { PageTouch(operations) }

/**
 * Holds each touch on the modified element as [touch], from its first finger down until its last
 * lifts, seen before any gesture of the element and taking nothing from them. [onDown] gets where
 * the touch went down, so a menu it opens can open there.
 */
internal fun Modifier.trackTouch(touch: PageTouch, onDown: (Offset) -> Unit = {}): Modifier = pointerInput(touch) {
    awaitEachGesture {
        onDown(awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).position)
        touch.down()
        try {
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
            } while (event.changes.any { it.pressed })
        } finally {
            // Also as the element leaves or its gesture is cut off, so no touch outlives its fingers.
            touch.up()
        }
    }
}
