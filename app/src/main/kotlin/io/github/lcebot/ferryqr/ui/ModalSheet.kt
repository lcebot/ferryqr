// ModalBottomSheet, SheetState and rememberBottomSheetState are experimental Material 3 APIs.
@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * How a [ModalSheet] closes. Closed from its content, the sheet slides away as when dismissed rather
 * than vanishing, and its closing follows with the reason it was closed for, as it does after a
 * dismissal. Covered by another app, the activity stops and draws no frames, so the slide would only
 * end on return; once stopped, the closing follows at once instead. It follows only once, whichever
 * of the slide, the stop and the sheet's own dismissal comes first.
 */
@Stable
internal class SheetCloser<T : Any>(
    val state: SheetState,
    private val scope: CoroutineScope,
    private val onClosed: State<(T) -> Unit>,
) {
    /** Why the sheet is sliding away, while it does. */
    private var closing: T? = null
    private var finished = false

    /** Slides the sheet away, for [reason]. */
    fun close(reason: T) {
        if (closing != null || finished) return
        closing = reason
        // A drag that catches the sheet as it goes keeps it open, and the next close slides it again.
        val _ = scope.launch { state.hide() }.invokeOnCompletion {
            if (state.isVisible) closing = null else finish(reason)
        }
    }

    /** The sheet was dismissed, for [reason] unless it was already sliding away for another. */
    fun dismissed(reason: T) = finish(closing ?: reason)

    /** The activity stopped, which ends a slide at once. */
    fun stopped() {
        closing?.let(::finish)
    }

    private fun finish(reason: T) {
        if (finished) return
        finished = true
        onClosed.value(reason)
    }
}

/**
 * The closing of a sheet that opens fully or not at all, with [onClosed] following once it has
 * closed, with the reason it was closed for.
 */
@Composable
internal fun <T : Any> rememberSheetCloser(onClosed: (T) -> Unit): SheetCloser<T> {
    val state = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
    )
    val scope = rememberCoroutineScope()
    val closed = rememberUpdatedState(onClosed)
    val closer = remember(state, scope) { SheetCloser(state, scope, closed) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { closer.stopped() }
    return closer
}

/**
 * A modal bottom sheet that stops below the status bar, closing through [closer]; a dismissal
 * closes it for [dismissal]. Reaching the top of the window, Material's sheet pads its content by as
 * much of the status bar as it still covers, so a sheet about as tall as the window changes height
 * while it is dragged. Every change moves the place the sheet rests at and snaps it there, which a
 * drag on the handle holds off but a drag that starts on scrolling content does not, so the sheet
 * would shake under the finger instead of following it. Padded outside, the sheet keeps one height
 * and its content needs no padding at the top.
 *
 * The sheet has a window of its own, whose bars are toned as [ProvideBarTone] tones every window:
 * the status bar by the window's backdrop under the sheet's scrim, which is what shows above the
 * sheet, and the navigation bar by the sheet itself, which runs under it. A window opened over the
 * sheet, as a dialog from its content, sees the same under its bars. Over a backdrop that is not
 * known, the sheet keeps Material's own toning, which follows the sheet's content colour.
 *
 * The content is drawn into a texture of its own, which the sheet moves and scales as one picture. A
 * back gesture scales the sheet a little further with each move of the finger, and text drawn
 * straight to the screen at each of those scales has every baseline rounded to a whole pixel, so the
 * lines would jump up and down against each other. The system scales a whole activity's picture
 * under the gesture in the same way. At rest the texture lies pixel on pixel and looks the same as
 * content drawn directly. It holds [SHEET_RUN_ON] below the content as well, for a scrolling area
 * that runs on there; whatever is drawn further out is cut off.
 */
@Composable
internal fun <T : Any> ModalSheet(
    closer: SheetCloser<T>,
    dismissal: T,
    content: @Composable ColumnScope.() -> Unit,
) {
    val backdrop = LocalBarBackdrop.current
    val scrim = BottomSheetDefaults.ScrimColor
    val sheet = BottomSheetDefaults.ContainerColor.brightness()
    UnderBars(SHEET_LEVEL, statusBar = { it.through(scrim) }, navigationBar = { sheet })
    // The scrim is drawn in the sheet's own window and laid over the backdrop here, so the layer
    // above, which is there for the windows over the sheet, is left out rather than counted twice.
    val darkStatus by rememberDarkIcons { backdrop.statusBar(below = SHEET_LEVEL).through(scrim) }
    val darkNavigation by rememberDarkIcons { sheet }
    ModalBottomSheet(
        onDismissRequest = { closer.dismissed(dismissal) },
        sheetState = closer.state,
        modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
        // Applied to the sheet's window whenever it changes, as Material sets the bars from these on every recomposition.
        properties = if (backdrop.known) {
            ModalBottomSheetProperties(
                isAppearanceLightStatusBars = darkStatus,
                isAppearanceLightNavigationBars = darkNavigation,
            )
        } else {
            ModalBottomSheetProperties()
        },
    ) {
        // Inside every scale the sheet applies, including the one Material puts on its content.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .runOn()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .padding(bottom = SHEET_RUN_ON),
            content = content,
        )
    }
}

/**
 * How far the scrolling area of a sheet runs on below the place it takes. A back gesture shrinks the
 * content by the share the sheet's width loses, 48dp at most, but the sheet's height by 24dp at
 * most, so the content needs up to about 140dp more on phones, and 170dp on ones 320dp wide, to still
 * reach the sheet's end. What is more than needed is only never seen.
 */
internal val SHEET_RUN_ON = 192.dp

/**
 * Lays a sheet's scrolling area out [SHEET_RUN_ON] taller than the place it takes, with the rest below
 * that place. Under a back gesture Material shrinks the content further than the sheet's height, so
 * an area as tall as the sheet would end in plain sight above the sheet's end and cut its rows off
 * there. Running on, it is cut by the sheet's own edge, and the gesture brings in the rows that were
 * below the window. The area ends in [SHEET_RUN_ON] of padding, so scrolled to its end it rests where
 * it would without, and it goes in [BringIntoSight].
 */
internal fun Modifier.runOn(): Modifier = layout { measurable, constraints ->
    val more = SHEET_RUN_ON.roundToPx()
    val placeable = measurable.measure(constraints.offset(vertical = more))
    layout(placeable.width, placeable.height - more) { placeable.place(0, 0) }
}

/**
 * Has the scrolling [area], which runs on as [runOn] has it, bring a row the focus moves to where it
 * shows, rather than only into the part below the sheet's end. A scrolling area inside [area] runs on
 * nowhere and needs the usual rule, given back to it by [LocalBringIntoViewSpec]; a text field is one.
 */
@Composable
internal fun BringIntoSight(area: @Composable () -> Unit) {
    val usual = LocalBringIntoViewSpec.current
    val more = with(LocalDensity.current) { SHEET_RUN_ON.roundToPx() }
    val inSight = remember(usual, more) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                usual.calculateScrollDistance(offset, size, containerSize - more)
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides inSight, content = area)
}

/**
 * The content of a sheet in a column within [padding], which scrolls where it is taller than the
 * sheet and then runs on below it as [runOn] has it.
 */
@Composable
internal fun SheetColumn(
    padding: PaddingValues = PaddingValues(),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    val usual = LocalBringIntoViewSpec.current
    BringIntoSight {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .runOn()
                .verticalScroll(rememberScrollState())
                .padding(bottom = SHEET_RUN_ON)
                .padding(padding),
            verticalArrangement = verticalArrangement,
            horizontalAlignment = horizontalAlignment,
        ) {
            CompositionLocalProvider(LocalBringIntoViewSpec provides usual) { content() }
        }
    }
}
