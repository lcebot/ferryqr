// ModalBottomSheet, SheetState and rememberBottomSheetState are experimental Material 3 APIs.
@file:OptIn(ExperimentalMaterial3Api::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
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
 * What [aboveSheet] shows stands on the sheet's top edge rather than in it, as wide as the sheet, so
 * it covers none of the sheet's content and follows the sheet as it moves.
 */
@Composable
internal fun <T : Any> ModalSheet(
    closer: SheetCloser<T>,
    dismissal: T,
    aboveSheet: (@Composable () -> Unit)? = null,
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
        dragHandle = {
            if (aboveSheet == null) BottomSheetDefaults.DragHandle() else HandleUnder(aboveSheet)
        },
        // Applied to the sheet's window whenever it changes, as Material sets the bars from these on every recomposition.
        properties = if (backdrop.known) {
            ModalBottomSheetProperties(
                isAppearanceLightStatusBars = darkStatus,
                isAppearanceLightNavigationBars = darkNavigation,
            )
        } else {
            ModalBottomSheetProperties()
        },
        content = content,
    )
}

/**
 * The sheet's handle, as wide as the sheet so it marks the sheet's top edge, with [above] standing
 * on that edge in a popup of its own, since the sheet clips what it holds to its shape. The popup
 * moves with the edge as the sheet slides or is dragged. Where the sheet reaches up to the status
 * bar and leaves no room above it, the popup stays below the bar, over the top of the sheet.
 */
@Composable
private fun HandleUnder(above: @Composable () -> Unit) {
    val density = LocalDensity.current
    var width by remember { mutableIntStateOf(0) }
    val statusBar = WindowInsets.statusBars.getTop(density)
    val position = remember(statusBar) { OnTopEdge(statusBar) }
    Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }, contentAlignment = Alignment.Center) {
        BottomSheetDefaults.DragHandle()
        Popup(popupPositionProvider = position) {
            Box(Modifier.width(with(density) { width.toDp() })) { above() }
        }
    }
}

/** Places a popup centred on its anchor with its bottom on the anchor's top, though never higher than [top]. */
private class OnTopEdge(private val top: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset = IntOffset(
        x = anchorBounds.center.x - popupContentSize.width / 2,
        y = maxOf(top, anchorBounds.top - popupContentSize.height),
    )
}
