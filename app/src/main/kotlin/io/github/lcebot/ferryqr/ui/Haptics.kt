package io.github.lcebot.ferryqr.ui

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

/**
 * Compose buttons give no haptic feedback of their own; every control goes through this. Each kind
 * of event has its own feel, and an action whose outcome gets feedback does not also buzz on press.
 */
class Haptics(private val feedback: HapticFeedback) {
    /** A plain button press or navigation. */
    fun tap() = feedback.performHapticFeedback(HapticFeedbackType.ContextClick)

    fun toggle(on: Boolean) =
        feedback.performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)

    /** Something finished successfully: a scan, a copy, a save, a reset. */
    fun confirm() = feedback.performHapticFeedback(HapticFeedbackType.Confirm)

    /** Something could not be done. */
    fun reject() = feedback.performHapticFeedback(HapticFeedbackType.Reject)

    /** A code was found: while the rest of the frame is still being read, or a mini program code located. */
    fun found() = feedback.performHapticFeedback(HapticFeedbackType.SegmentTick)

    /** The lightest feedback, for selections and for passing a step while dragging. */
    fun step() = feedback.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)

    /** A drag crossed the point where letting go acts, either way, as a notification swiped feels the same both ways. */
    fun threshold() = feedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)

    /** A slider picked up, as a drag that has crossed the point where it takes hold. */
    fun grab() = feedback.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)

    /** A slider let go. */
    fun release() = feedback.performHapticFeedback(HapticFeedbackType.GestureEnd)
}

@Composable
fun rememberHaptics(): Haptics {
    val feedback = LocalHapticFeedback.current
    return remember(feedback) { Haptics(feedback) }
}

/**
 * The grab and the release of a slider, from its [interactions], one of each for every gesture. A
 * finger on the slider arrives as a press, and one that goes on to drag cancels that press around
 * the start of the drag, so a cancelled press is no release: the drag's own end is, and a press that
 * scrolling the page takes over ends unfelt. The feedback for each step is the caller's, in its
 * value change.
 */
@Composable
internal fun SliderGrabHaptics(interactions: InteractionSource, haptics: Haptics) {
    LaunchedEffect(interactions, haptics) {
        var held = false
        interactions.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    haptics.grab()
                    held = true
                }
                is DragInteraction.Start -> {
                    if (!held) haptics.grab()
                    held = true
                }
                is PressInteraction.Release, is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    if (held) haptics.release()
                    held = false
                }
            }
        }
    }
}
