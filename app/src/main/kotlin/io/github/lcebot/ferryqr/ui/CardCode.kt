@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.ferryqr.LongCodeEnlarge
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.generate.CodeType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterIsInstance

/** The code's height while small; a wide linear code grows sideways from it. */
private val CODE_HEIGHT = 160.dp

/** The white margin [TiltedCode] keeps around the code, so the small card shows it at full width. */
private val TILTED_FRAME = CODE_BORDER * 2

/** The space between a code and the hint under it. */
internal val CODE_HINT_GAP = 8.dp

/**
 * The shortest side a code is given before its slot offers it over the whole window instead. Below
 * it a dense code is too small for another phone to read from any distance, and the create page's
 * placeholder has no room for its 56dp icon and its words, which run into each other.
 */
private val MIN_CODE_SIDE = 96.dp

/** Whether a code's shorter [side] is too small to show it, so its slot offers it over the whole window. */
private fun crampedAt(side: Dp): Boolean = side < MIN_CODE_SIDE

/** What a [CodeSlot] shows: the code, the button that opens it over the whole window, or nothing. */
private enum class SlotShows { CODE, BUTTON, NOTHING }

/**
 * Where a part is on screen, read only when the full-window view opens, so following the sheet
 * as it moves recomposes nothing.
 */
private class Place {
    var coordinates: LayoutCoordinates? = null

    /** The part's bounds in the window, or null while it is not laid out. */
    fun bounds(): Rect? = coordinates?.takeIf { it.isAttached }?.boundsInWindow()
}

/** The code a card shows and how it is drawn. A [picture] is not drawn from content. */
private data class CardDrawing(
    val format: CodeType,
    val bitmap: Bitmap,
    val tilted: Boolean,
    val stretched: Boolean,
    val picture: Boolean,
)

/**
 * The code on white, since readers expect dark modules on light. A tap grows it as large as the
 * sheet allows, so another phone can scan it from a distance, and a second tap returns it. The room
 * is measured from the window as it is, less the [reserve] the sheet keeps above and below the code
 * and its hint, so a turned phone or a resized window never lets the code outgrow the screen. A
 * [long] code, a barcode or a PDF417, is tilted along the diagonal, stretched taller, or shown level
 * over the whole window, as the settings choose, and a tilted one stays level when the area is wide
 * anyway. [onChangeFormat], when given, is a long press. A [picture], such as a photographed code,
 * is scaled and smoothed like one rather than drawn from content one pixel per module.
 * [format] is what [bitmap] is drawn as: a drawing in another format crossfades in, and one in the
 * same format, as when the card is built again, simply replaces it.
 */
@Composable
internal fun CodeImage(
    bitmap: Bitmap,
    format: CodeType,
    long: Boolean,
    onChangeFormat: (() -> Unit)?,
    reserve: Dp,
    modifier: Modifier = Modifier,
    picture: Boolean = false,
) {
    val density = LocalDensity.current
    val settings = rememberAppSettings()
    val mode by settings.longCodeEnlarge.flow.collectAsStateWithLifecycle()
    val brighten by settings.fullBrightness.flow.collectAsStateWithLifecycle()
    val aspect = bitmap.width.toFloat() / bitmap.height
    var enlarged by rememberSaveable { mutableStateOf(false) }
    // The height of the hint for the size the code is going to, so an enlarged code leaves room for
    // the hint that tells how to shrink it.
    var hintHeight by remember { mutableIntStateOf(0) }
    val windowHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    val bars = with(density) { (WindowInsets.systemBars.getTop(this) + WindowInsets.systemBars.getBottom(this)).toDp() }
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        val tilted = long && mode == LongCodeEnlarge.TILT
        val stretched = long && mode == LongCodeEnlarge.STRETCH
        val fullScreen = long && mode == LongCodeEnlarge.FULL_SCREEN
        val small = minOf(CODE_HEIGHT * maxOf(aspect, 1f), maxWidth)
        val hintRoom = with(density) { hintHeight.toDp() }
        // The height the sheet has for the code with the rest of the card around it in sight.
        val sheetRoom = windowHeight - bars - reserve - CODE_HINT_GAP - hintRoom
        val room = maxOf(sheetRoom, small / aspect)
        val bigWidth = if (long) maxWidth else minOf(maxWidth, room * aspect)
        val bigHeight = when {
            tilted -> room
            stretched -> minOf(room, maxWidth)
            else -> bigWidth / aspect
        }
        val areaWidth = if (enlarged) bigWidth else small
        val areaHeight = when {
            enlarged -> bigHeight
            tilted -> small / aspect + TILTED_FRAME
            else -> small / aspect
        }
        val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Dp>()
        // Read only while the area is laid out, so the springs resize it without composing it again.
        val width = animateDpAsState(areaWidth, spatial, label = "code-width")
        val height = animateDpAsState(areaHeight, spatial, label = "code-height")
        val shape = MaterialTheme.shapes.largeIncreased
        val side = minOf(maxWidth, sheetRoom)
        CodeSlot(
            code = bitmap,
            long = long,
            side = side,
            shape = shape,
            tapLabel = stringResource(if (enlarged) R.string.code_shrink else R.string.code_enlarge),
            onChangeFormat = onChangeFormat,
            // A long code the settings show over the whole window opens there; any other grows in place.
            onTap = if (fullScreen) null else ({ enlarged = !enlarged }),
        ) { taps, place ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(CODE_HINT_GAP),
            ) {
                // The area takes its size from the springs above and holds the transition to it, so
                // both pictures share the one resize.
                FormatCrossfade(
                    targetState = CardDrawing(format, bitmap, tilted, stretched, picture),
                    contentKey = { it.format },
                    modifier = Modifier
                        .layout { measurable, constraints ->
                            val shownWidth = constraints.constrainWidth(width.value.roundToPx())
                            val shownHeight = constraints.constrainHeight(height.value.roundToPx())
                            val placeable = measurable.measure(Constraints.fixed(shownWidth, shownHeight))
                            layout(shownWidth, shownHeight) { placeable.place(0, 0) }
                        }
                        .then(place),
                    label = "card-code",
                ) { drawn ->
                    if (drawn.tilted) {
                        TiltedCode(drawn.bitmap, DpSize(areaWidth, areaHeight), shape, Modifier.fillMaxSize(), taps)
                    } else {
                        PlainCode(
                            drawn.bitmap,
                            Modifier.fillMaxSize().then(taps),
                            shape = shape,
                            // A stretched code fills its area at every size on the way, its bars only
                            // growing or shrinking in height.
                            tall = drawn.stretched,
                            picture = drawn.picture,
                        )
                    }
                }
                val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
                val resize = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
                AnimatedContent(
                    targetState = enlarged,
                    transitionSpec = { crossfadeResizing(fade, resize) },
                    label = "code-hint",
                ) { big ->
                    val hint = when {
                        big && onChangeFormat != null -> R.string.code_tap_shrink_switch
                        big -> R.string.code_tap_shrink
                        onChangeFormat != null -> R.string.code_tap_enlarge_switch
                        else -> R.string.code_tap_enlarge
                    }
                    CodeHint(
                        hint,
                        // Only the hint coming in is measured, not the one fading out.
                        if (big == enlarged) Modifier.onSizeChanged { hintHeight = it.height } else Modifier,
                    )
                }
            }
        }
        // An enlarged code is there to be scanned from another device, so like the full-window one it
        // keeps the screen on, and bright where the settings ask for it, but only while the enlarged
        // code itself shows rather than the button that stands in for it.
        if (enlarged && !crampedAt(side)) {
            KeepScreenOn()
            if (brighten) FullBrightness()
        }
    }
}

/**
 * Where FerryQR shows a code it drew: on a result card and on the create page. With room for it, the
 * slot shows [content], the code with its hint, given the [taps] that go on the code and the [place]
 * that goes on what the full-window view grows out of. When the code's shorter [side] would come
 * under [MIN_CODE_SIDE], as on the create page with the keyboard up, a button takes their place, and
 * the two fade into each other while the slot springs to the new size. A tap on the code runs
 * [onTap], or opens the code over the whole window without one; a tap on the button always opens
 * it, growing out of the button. A long press on either runs [onChangeFormat], when given. Without a
 * [code], as before the create page has made one, nothing takes a tap, and with too little room the
 * slot shows nothing until there is a code to open. A [long] code, a barcode or a PDF417, is shown
 * level over the whole window. The taps on the code clip their ripple to [shape] and are announced
 * with [tapLabel].
 */
@Composable
internal fun CodeSlot(
    code: Bitmap?,
    long: Boolean,
    side: Dp,
    shape: Shape,
    tapLabel: String,
    onChangeFormat: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onTap: (() -> Unit)? = null,
    content: @Composable (taps: Modifier, place: Modifier) -> Unit,
) {
    val haptics = rememberHaptics()
    val brighten by rememberAppSettings().fullBrightness.flow.collectAsStateWithLifecycle()
    var overlay by rememberSaveable { mutableStateOf(false) }
    var source by remember { mutableStateOf<Rect?>(null) }
    val codePlace = remember { Place() }
    val buttonPlace = remember { Place() }
    val longPressLabel = stringResource(R.string.code_change_format)
    fun open(from: Place) {
        source = from.bounds()
        overlay = true
    }
    val taps = if (code == null) {
        Modifier
    } else {
        Modifier.codeTaps(
            shape = shape,
            tapLabel = tapLabel,
            onTap = {
                haptics.tap()
                if (onTap != null) onTap() else open(codePlace)
            },
            onLongPress = onChangeFormat,
            longPressLabel = longPressLabel,
        )
    }
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val resize = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    AnimatedContent(
        targetState = when {
            !crampedAt(side) -> SlotShows.CODE
            code == null -> SlotShows.NOTHING
            else -> SlotShows.BUTTON
        },
        transitionSpec = { crossfadeResizing(fade, resize) },
        contentAlignment = Alignment.Center,
        modifier = modifier,
        label = "code-slot",
    ) { shows ->
        when (shows) {
            // An empty slot keeps its size, so nothing else on the page moves.
            SlotShows.NOTHING -> Box(Modifier.fillMaxSize())
            SlotShows.BUTTON -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                FullScreenButton(
                    onTap = {
                        haptics.tap()
                        open(buttonPlace)
                    },
                    onLongPress = onChangeFormat,
                    longPressLabel = longPressLabel,
                    modifier = Modifier.onGloballyPositioned { buttonPlace.coordinates = it },
                )
            }
            SlotShows.CODE -> content(taps, Modifier.onGloballyPositioned { codePlace.coordinates = it })
        }
    }
    if (overlay && code != null) CodeOverlay(code, brighten, source, onDismiss = { overlay = false }, long = long)
}

/** Whether a press on the full-screen button was held into a long press, so its release opens nothing. */
private class HeldPress {
    var held = false
}

/**
 * The tonal button that stands in for a code with too little room, opening it over the whole window
 * on [onTap]. A press held as long as the system's long press runs [onLongPress], felt as the system
 * feels one, as on the code itself. A button has no long press of its own, so the long press is
 * followed from the button's presses and announced with [longPressLabel], as on the code.
 */
@Composable
private fun FullScreenButton(
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
    longPressLabel: String,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val timeout = LocalViewConfiguration.current.longPressTimeoutMillis
    val interactions = remember { MutableInteractionSource() }
    val press = remember { HeldPress() }
    val longPress by rememberUpdatedState(onLongPress)
    LaunchedEffect(interactions, timeout) {
        // A release or a cancel before the timeout ends the wait, since each press interaction
        // replaces the one before it; hover and focus leave a held press running.
        interactions.interactions.filterIsInstance<PressInteraction>().collectLatest { interaction ->
            if (interaction !is PressInteraction.Press) return@collectLatest
            press.held = false
            val run = longPress ?: return@collectLatest
            delay(timeout)
            press.held = true
            haptics.longPress()
            run()
        }
    }
    FilledTonalButton(
        onClick = { if (press.held) press.held = false else onTap() },
        shapes = ButtonDefaults.shapes(),
        // The button's own words name its tap; only the long press, which the button does not know
        // of, needs an action of its own.
        modifier = if (onLongPress == null) {
            modifier
        } else {
            modifier.semantics {
                onLongClick(label = longPressLabel) {
                    onLongPress()
                    true
                }
            }
        },
        interactionSource = interactions,
    ) {
        Icon(painterResource(R.drawable.ic_open_in_full), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.code_view_full_screen))
    }
}

/**
 * A code at [targetState] that may be drawn in another format, its [contentKey] being the format
 * drawn. A drawing in another format crossfades in over the one shown, within the size its caller
 * gives it, as a deliberate change of format is worth showing; one in the same format, as a
 * keystroke or the card being built again makes, simply replaces the one shown.
 */
@Composable
internal fun <S> FormatCrossfade(
    targetState: S,
    contentKey: (S) -> Any?,
    label: String,
    modifier: Modifier = Modifier,
    content: @Composable (S) -> Unit,
) {
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    AnimatedContent(
        targetState = targetState,
        contentKey = contentKey,
        transitionSpec = { fadeIn(fade) togetherWith fadeOut(fade) using null },
        contentAlignment = Alignment.Center,
        modifier = modifier,
        label = label,
    ) { shown ->
        content(shown)
    }
}

/**
 * Taps on a code, their ripple clipped to [shape], the outline of the code and the white around it.
 * [onTap] enlarges the code or opens it over the whole window; [onLongPress], when given, offers
 * another format, felt as the system feels any long press.
 */
private fun Modifier.codeTaps(
    shape: Shape,
    tapLabel: String,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
    longPressLabel: String,
): Modifier = clip(shape).combinedClickable(
    onClickLabel = tapLabel,
    onLongClickLabel = if (onLongPress != null) longPressLabel else null,
    onLongClick = onLongPress,
    onClick = onTap,
)

/** What a tap and a long press on a code do, in small muted type under it. */
@Composable
internal fun CodeHint(@StringRes hint: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(hint),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = modifier,
    )
}
