@file:OptIn(ExperimentalLayoutApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private const val MAX_FIELD_LINES = 4

/** The parts of the create page, measured one after another since the field's lines depend on the rest. */
private enum class GeneratorSlot { CHIPS, TOOLBAR, PROBE, GOAL, FIELD, CODE }

/**
 * The text field's height as it springs from one line count to another, and the lines it is drawn
 * with on the way.
 *
 * The field is drawn at the smaller of the two counts and stretched to the height reached, so its
 * outline and the supporting text under it travel with the spring both ways. Growing, it takes its
 * new lines once the height has reached the new one, where it has room for them; from then on it is
 * never shorter than they need, so it bounces only outward. Shrinking, it takes its fewer lines at
 * once and is never squeezed below them, so the spring never cuts into it on the way down.
 */
private class FieldSpring {
    private var height: SpringFollower<Float, AnimationVector1D>? = null
    private var goal = 0
    private var following: Job? = null

    /** The lines the field is drawn with, 0 before it is first measured. */
    var lines = 0
        private set

    /**
     * Moves toward [goal], the field's height at [target] lines, on [spec], and gives the height
     * reached. Read while measuring, so the layout measures again on every frame of the spring.
     */
    fun follow(target: Int, goal: Int, scope: CoroutineScope, spec: FiniteAnimationSpec<Float>): Int {
        val shown = height ?: SpringFollower(Animatable(goal.toFloat())).also {
            height = it
            this.goal = goal
        }
        if (goal != this.goal) {
            this.goal = goal
            following?.cancel()
            following = scope.launch { shown.follow(goal.toFloat(), spec) }
        }
        val now = shown.value.value.roundToInt()
        if (lines == 0 || target < lines || now >= goal) lines = target
        return now
    }
}

/**
 * Places the create page's format [chips], its [code] area, the [toolbar] and the text [field], each
 * [gap] apart. Upright, the code sits between the chips and the toolbar; [sideBySide], it takes one
 * half of the width and the controls the other. [field] is shown with the number of lines it is
 * given, and [fieldProbe] is the field with the number of lines it is given, measured but never
 * shown. [onSnackbarLift] learns how far above the bottom of the layout the toolbar ends upright,
 * which the snackbar has to stay clear of; sideways it learns 0, as the snackbar then keeps to the
 * code's half.
 */
@Composable
internal fun GeneratorLayout(
    sideBySide: Boolean,
    gap: Dp,
    chips: @Composable () -> Unit,
    code: @Composable () -> Unit,
    toolbar: @Composable () -> Unit,
    field: @Composable (lines: Int) -> Unit,
    fieldProbe: @Composable (lines: Int) -> Unit,
    onSnackbarLift: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    // One content for each line count, made once per composition, so measuring again with the
    // same count does not compose the field again.
    val fieldWith: List<@Composable () -> Unit> = List(MAX_FIELD_LINES) { index -> @Composable { field(index + 1) } }
    val probeWith: List<@Composable () -> Unit> = List(MAX_FIELD_LINES) { index -> @Composable { fieldProbe(index + 1) } }
    val ime = WindowInsets.ime
    val imeTarget = WindowInsets.imeAnimationTarget
    val navigationBars = WindowInsets.navigationBars
    val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
    val fieldSpring = remember { FieldSpring() }
    val scope = rememberCoroutineScope()
    val resize = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()

    // Everything fits on one screen: the text field gives up lines first, then the code shrinks.
    // The line count follows where the keyboard is heading rather than each frame of its
    // animation, so the field changes size once, as the keyboard starts to move, and the
    // page settles in one motion with it. The keyboard also closes when a menu or the share
    // sheet takes focus, and the field then grows while the keyboard leaves, rather than
    // the code first filling the space and giving it back afterwards.
    SubcomposeLayout(modifier) { constraints ->
        val gapPx = gap.roundToPx()
        val navigation = navigationBars.getBottom(this)
        val keyboardNow = (ime.getBottom(this) - navigation).coerceAtLeast(0)
        val keyboardTarget = (imeTarget.getBottom(this) - navigation).coerceAtLeast(0)
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val controlsWidth = if (sideBySide) (width - gapPx) / 2 else width
        val controls = Constraints(maxWidth = controlsWidth)
        val chipsRow = subcompose(GeneratorSlot.CHIPS, chips).map { it.measure(controls) }
        val toolbarRow = subcompose(GeneratorSlot.TOOLBAR, toolbar).map { it.measure(controls) }
        val oneLine = subcompose(GeneratorSlot.PROBE, probeWith[0]).maxOfOrNull { it.measure(controls).height } ?: 0
        val chipsHeight = chipsRow.maxOfOrNull { it.height } ?: 0
        val toolbarHeight = toolbarRow.maxOfOrNull { it.height } ?: 0
        // Upright, the code's area keeps a square as wide as the page before the field takes more lines.
        val roomForField = height - keyboardTarget - chipsHeight - toolbarHeight - gapPx * 2 -
            if (sideBySide) 0 else gapPx + width
        val perLine = lineHeight.toPx().roundToInt()
        val lines = (MAX_FIELD_LINES downTo 1).firstOrNull { oneLine + perLine * (it - 1) <= roomForField } ?: 1
        // How tall the field ends at those lines, measured rather than counted, so the spring lands
        // exactly where the field then stands.
        val goal = if (lines == 1) {
            oneLine
        } else {
            subcompose(GeneratorSlot.GOAL, probeWith[lines - 1]).maxOfOrNull { it.measure(controls).height } ?: oneLine
        }
        val reached = fieldSpring.follow(lines, goal, scope, resize)
        val fieldRow = subcompose(GeneratorSlot.FIELD, fieldWith[fieldSpring.lines - 1])
            .map { it.measure(Constraints(maxWidth = controlsWidth, minHeight = reached)) }
        val fieldHeight = fieldRow.maxOfOrNull { it.height } ?: 0
        // The page moves up with the keyboard frame by frame, as padding for it would.
        val available = (height - keyboardNow).coerceAtLeast(0)
        val codeWidth = if (sideBySide) controlsWidth else width
        val codeHeight = if (sideBySide) {
            available
        } else {
            (available - chipsHeight - toolbarHeight - fieldHeight - gapPx * 3).coerceAtLeast(0)
        }
        val codeBox = subcompose(GeneratorSlot.CODE, code).map { it.measure(Constraints.fixed(codeWidth, codeHeight)) }
        // Compose text fields keep the keyboard from taking the whole screen, so the field has to
        // stay in sight above it. When the controls are taller than the room left, sideways or
        // upright with no room left for the code, they rise by the difference: the chips and the
        // toolbar go past the top edge, and the field ends where the keyboard starts.
        val column = chipsHeight + toolbarHeight + fieldHeight + gapPx * 2 + if (sideBySide) 0 else codeHeight + gapPx
        val chipsY = -(column - available).coerceAtLeast(0)
        val controlsX = if (sideBySide) codeWidth + gapPx else 0
        val codeY = if (sideBySide) 0 else chipsY + chipsHeight + gapPx
        val toolbarY = if (sideBySide) chipsY + chipsHeight + gapPx else codeY + codeHeight + gapPx
        val fieldY = toolbarY + toolbarHeight + gapPx
        onSnackbarLift(if (sideBySide) 0 else available - toolbarY)
        layout(width, height) {
            chipsRow.forEach { it.placeRelative(controlsX, chipsY) }
            codeBox.forEach { it.placeRelative(0, codeY) }
            toolbarRow.forEach { it.placeRelative(controlsX, toolbarY) }
            fieldRow.forEach { it.placeRelative(controlsX, fieldY) }
        }
    }
}
