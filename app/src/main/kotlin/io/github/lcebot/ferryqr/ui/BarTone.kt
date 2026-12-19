package io.github.lcebot.ferryqr.ui

import android.graphics.RectF
import android.os.SystemClock
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntSize
import androidx.core.view.WindowCompat
import io.github.lcebot.ferryqr.scan.BarStrips
import io.github.lcebot.ferryqr.scan.luma
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** Icons over a brightness above this turn dark. */
private const val DARK_ICONS_ABOVE = 0.6f

/** Icons over a brightness below this turn light; between the two they stay as they are. */
private const val LIGHT_ICONS_BELOW = 0.45f

/** Where icons with nothing to stay as start, halfway between the two. */
private const val FIRST_DARK_ABOVE = (DARK_ICONS_ABOVE + LIGHT_ICONS_BELOW) / 2

/** Icons that switched hold for at least this long, so a picture that flickers does not flicker them. */
private const val ICON_HOLD_MS = 300L

/**
 * The brightness of this colour, 0 black to 1 white, on the scale a camera's luma plane holds, so
 * a colour and the camera's picture are judged alike.
 */
internal fun Color.brightness(): Float =
    luma((red * 255).roundToInt(), (green * 255).roundToInt(), (blue * 255).roundToInt()) / 255f

/** This brightness seen through [scrim], laid over it at the scrim's own alpha. */
internal fun Float.through(scrim: Color): Float = this * (1 - scrim.alpha) + scrim.brightness() * scrim.alpha

/**
 * A surface over a window's page at [level], telling how bright it is under the status bar and
 * under the navigation bar from how bright what lies under it is.
 */
internal class BarLayer(
    val level: Int,
    val statusBar: (under: Float) -> Float,
    val navigationBar: (under: Float) -> Float,
)

/**
 * The level of a shown [ModalSheet]'s scrim and sheet, above every surface of a page, which the
 * windows above the sheet's own see under their bars.
 */
internal const val SHEET_LEVEL = Int.MAX_VALUE - 1

/**
 * What lies under the system bars of an activity's window: the [page]'s own colour, and over it the
 * surfaces on the page, a higher level over a lower one, as they are drawn. The levels order them
 * however their parts happen to be composed. Each is read while deciding rather than while
 * composing, so a picture that changes all the time decides again without composing anything.
 *
 * A window over another app cannot see what lies under it, which is not [known] then; its windows
 * keep the bars as the theme sets them.
 */
@Stable
internal class BarBackdrop(val known: Boolean, private val page: () -> Float) {
    private val layers = mutableStateListOf<BarLayer>()

    /**
     * Whether the activity's navigation bar holds buttons, which only the activity's own window can
     * tell: a dialog window that fits its content inside the bars hears of no insets.
     */
    var buttons by mutableStateOf(false)

    /** How bright it is under the status bar, from the surfaces below [below] alone. */
    fun statusBar(below: Int = Int.MAX_VALUE): Float =
        layers.fold(page()) { under, layer -> if (layer.level < below) layer.statusBar(under) else under }

    /** How bright it is under the navigation bar, from the surfaces below [below] alone. */
    fun navigationBar(below: Int = Int.MAX_VALUE): Float =
        layers.fold(page()) { under, layer -> if (layer.level < below) layer.navigationBar(under) else under }

    fun add(layer: BarLayer) {
        val above = layers.indexOfFirst { it.level > layer.level }
        if (above < 0) layers += layer else layers.add(above, layer)
    }

    fun remove(layer: BarLayer) {
        layers -= layer
    }
}

internal val LocalBarBackdrop = staticCompositionLocalOf<BarBackdrop> { error("No bar backdrop provided") }

/**
 * Every window of the activity takes the icons on its system bars from what lies under them, so
 * they stay legible: light over a dark picture or page, dark over a light one. The activity's window
 * is toned here from its [BarBackdrop], which [content] adds its surfaces to through [UnderBars];
 * a sheet, a dialog or the full-window code tones its own window from the same backdrop, as dimmed
 * as its window shows it, or from what it draws itself.
 *
 * A [seeThrough] window shows another app under its bars, which it cannot see, so its backdrop is
 * not known: the activity's window and the sheets and dialogs over it keep the bars as the theme
 * sets them, and only what draws its own backdrop, as the full-window code, tones them.
 */
@Composable
internal fun ProvideBarTone(seeThrough: Boolean = false, content: @Composable () -> Unit) {
    val page by rememberUpdatedState(MaterialTheme.colorScheme.background.brightness())
    val backdrop = remember(seeThrough) { BarBackdrop(known = !seeThrough) { page } }
    val buttons = buttonBar().shown
    SideEffect { backdrop.buttons = buttons }
    CompositionLocalProvider(LocalBarBackdrop provides backdrop) {
        // A shown sheet and its scrim lie in a window above this one, so they are not under its bars.
        if (backdrop.known) {
            ToneBars(
                { backdrop.statusBar(below = SHEET_LEVEL) },
                { backdrop.navigationBar(below = SHEET_LEVEL) },
                buttons,
            )
        }
        content()
    }
}

/**
 * Lays a surface over the window's page at [level] while in composition: [statusBar] and
 * [navigationBar] give how bright it is under each bar from how bright what lies under it is, and
 * are read only while deciding.
 */
@Composable
internal fun UnderBars(
    level: Int,
    statusBar: (under: Float) -> Float,
    navigationBar: (under: Float) -> Float = statusBar,
) {
    val backdrop = LocalBarBackdrop.current
    val status by rememberUpdatedState(statusBar)
    val navigation by rememberUpdatedState(navigationBar)
    DisposableEffect(backdrop, level) {
        val layer = BarLayer(level, { status(it) }, { navigation(it) })
        backdrop.add(layer)
        onDispose { backdrop.remove(layer) }
    }
}

/**
 * Whether icons over [brightness] are dark. They turn dark once it rises above [DARK_ICONS_ABOVE]
 * and light once it falls below [LIGHT_ICONS_BELOW], and each switch holds for [ICON_HOLD_MS], so a
 * picture hovering about one level, or flickering, never flickers them.
 */
@Composable
internal fun rememberDarkIcons(brightness: () -> Float): State<Boolean> {
    val current by rememberUpdatedState(brightness)
    // Read once, not followed, as the effect below follows it; followed here, a picture that changes
    // on every frame would compose its caller again on every frame.
    val dark = remember { mutableStateOf(Snapshot.withoutReadObservation { brightness() } > FIRST_DARK_ABOVE) }
    LaunchedEffect(Unit) {
        var switchedAt = Long.MIN_VALUE / 2
        snapshotFlow { current() }.collectLatest { level ->
            val wanted = when {
                level > DARK_ICONS_ABOVE -> true
                level < LIGHT_ICONS_BELOW -> false
                else -> dark.value
            }
            if (wanted == dark.value) return@collectLatest
            // A newer level cancels the wait, and decides again against the same switch.
            delay(switchedAt + ICON_HOLD_MS - SystemClock.uptimeMillis())
            dark.value = wanted
            switchedAt = SystemClock.uptimeMillis()
        }
    }
    return dark
}

/**
 * How far in from each side of the window the navigation bar's buttons reach, all none with the
 * gesture handle, which takes no taps.
 */
private class ButtonBar(val left: Int, val right: Int, val bottom: Int) {
    val shown: Boolean get() = left > 0 || right > 0 || bottom > 0
}

@Composable
private fun buttonBar(): ButtonBar {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val tappable = WindowInsets.tappableElement
    return ButtonBar(tappable.getLeft(density, direction), tappable.getRight(density, direction), tappable.getBottom(density))
}

/**
 * Tones the bars of the window this is composed in, the activity's or a dialog's own, by how bright
 * it is under the [statusBar] and the [navigationBar]. The navigation bar is toned only while it
 * holds [buttons]; the gesture handle is left to the system, which tones it by what lies under it.
 * A window that fits its content inside the bars hears of no insets, so it passes [buttons] as the
 * activity's window tells them.
 */
@Composable
internal fun ToneBars(statusBar: () -> Float, navigationBar: () -> Float, buttons: Boolean = buttonBar().shown) {
    val view = LocalView.current
    val window = remember(view) { view.hostWindow() }
    val darkStatus = rememberDarkIcons(statusBar)
    val darkNavigation = rememberDarkIcons(navigationBar)
    LaunchedEffect(window, buttons) {
        if (window == null) return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        snapshotFlow { darkStatus.value to darkNavigation.value }.collect { (status, navigation) ->
            controller.isAppearanceLightStatusBars = status
            if (buttons) controller.isAppearanceLightNavigationBars = navigation
        }
    }
}

/**
 * Material's alert dialog, whose window dims what lies behind it, so its bars are toned by the
 * window's backdrop as dimmed. The toning rides in the icon slot, which every dialog of the app
 * fills, since it lays out nothing of its own there and so leaves the dialog's layout as it is.
 */
@Composable
internal fun TonedAlertDialog(
    onDismissRequest: () -> Unit,
    @DrawableRes icon: Int,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        dismissButton = dismissButton,
        icon = {
            DimmedBars()
            Icon(painterResource(icon), contentDescription = null)
        },
        title = title,
        text = text,
    )
}

/**
 * Tones the bars of the dialog window this is composed in by the backdrop as the window dims it,
 * and leaves them as the theme sets them over a backdrop that is not known.
 */
@Composable
private fun DimmedBars() {
    val backdrop = LocalBarBackdrop.current
    if (!backdrop.known) return
    val view = LocalView.current
    val dim = remember(view) {
        val attributes = view.hostWindow()?.attributes
        if (attributes != null && attributes.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) attributes.dimAmount else 0f
    }
    val shade = Color.Black.copy(alpha = dim)
    ToneBars(
        { backdrop.statusBar().through(shade) },
        { backdrop.navigationBar().through(shade) },
        buttons = backdrop.buttons,
    )
}

/**
 * Where the system bars lie over a view of [size] that fills the window: the status bar's strip
 * along the top, and, while the navigation bar holds buttons, its strip along the side it is on;
 * null before the view has a size.
 */
@Composable
internal fun barStrips(size: IntSize): BarStrips? {
    val statusTop = WindowInsets.statusBars.getTop(LocalDensity.current)
    val buttons = buttonBar()
    if (size.width <= 0 || size.height <= 0) return null
    val width = size.width.toFloat()
    val height = size.height.toFloat()
    val navigation = when {
        buttons.bottom > 0 -> RectF(0f, height - buttons.bottom, width, height)
        buttons.right > 0 -> RectF(width - buttons.right, 0f, width, height)
        buttons.left > 0 -> RectF(0f, 0f, buttons.left.toFloat(), height)
        else -> null
    }
    return BarStrips(width, height, RectF(0f, 0f, width, statusTop.toFloat()), navigation)
}
