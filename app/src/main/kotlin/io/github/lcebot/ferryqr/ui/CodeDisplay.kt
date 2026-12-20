// No opt-in: Dialog, PredictiveBackHandler and MaterialTheme.motionScheme are all stable APIs.
package io.github.lcebot.ferryqr.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import io.github.lcebot.ferryqr.R
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** Space kept clear around a code shown over the whole window, as its quiet zone and more. */
private val OVERLAY_MARGIN = 24.dp

/** What a code shown over the whole window lies on, white in every theme, as readers expect dark modules on light. */
private val BACKDROP = Color.White

/**
 * The white kept around a code on a card of its own: around the create page's code, around a tilted
 * code, and around a long code stretched taller than its own shape, where it takes the place of the
 * margin above and below the bars, which would otherwise stretch with them. [PlainCode] draws all of
 * these cards.
 */
internal val CODE_BORDER = 8.dp

/**
 * The smallest width, in dp, of the screens on which the system ignores an app's orientation
 * request at FerryQR's target SDK, leaving the screen as the user holds it.
 */
private const val ORIENTATION_IGNORED_FROM_DP = 600

/** How far a back gesture shrinks the full-window code before it lets go. */
private const val BACK_SHRINK = 0.2f

/** Keeps how far an animation of the full-window code had got across a recreated activity. */
private val ProgressSaver = Saver<Animatable<Float, AnimationVector1D>, Float>(
    save = { it.value },
    restore = { Animatable(it) },
)

/**
 * The window [View] belongs to: a dialog's or a sheet's own window when it has one, else the
 * activity's. Brightness and keeping the screen on are set on it.
 */
internal fun View.hostWindow(): Window? {
    var current: Any? = this
    while (current is View) {
        if (current is DialogWindowProvider) return current.window
        current = current.parent
    }
    return context.activity()?.window
}

/** The activity this context belongs to, through any wrappers such as a dialog's theme. */
private fun Context.activity(): Activity? {
    var context: Context? = this
    while (context is ContextWrapper) {
        if (context is Activity) return context
        context = context.baseContext
    }
    return null
}

/**
 * Turns the screen to full brightness while in composition, so another device reads the code more
 * easily, and gives back the window's own setting after. Only this window changes, never the
 * system's brightness.
 */
@Composable
fun FullBrightness() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.hostWindow()
        val previous = window?.attributes?.screenBrightness
        if (window != null) {
            window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL }
        }
        onDispose {
            if (window != null && previous != null) window.attributes = window.attributes.apply { screenBrightness = previous }
        }
    }
}

/** Keeps the screen on while in composition, as a code on show must not go dark. */
@Composable
internal fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/**
 * A code shown over the whole window on white, as large as the window lets it be. It grows out of
 * what stands for the code on the page, whose bounds in the window [source] gives, and returns into
 * what stands for it as it closes, by a tap or a back gesture, which shrinks it as it goes; the two
 * differ where the page changed beneath, as a button giving way to the code.
 *
 * A [long] code, a barcode or a PDF417, is shown level, one of the ways the settings offer to
 * enlarge it. The screen turns sideways while it shows, where the code is longest, and turns back
 * when it closes, even when the activity was recreated for the turn. A screen about to turn fades
 * the code in and out instead, since the card's code is where it was only in the window's earlier
 * shape. A large screen, where the system does not turn for the app, grows the code as it stays.
 * A long code is stretched as tall as the window lets it be, as [PlainCode] stretches one. Any other
 * code keeps its own shape and the screen its orientation.
 */
@Composable
fun CodeOverlay(
    code: Bitmap,
    brighten: Boolean,
    source: () -> Rect?,
    onDismiss: () -> Unit,
    long: Boolean,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = false,
        ),
    ) {
        val view = LocalView.current
        DisposableEffect(view) {
            // The white backdrop is the dialog's own; the platform's dimming and window motion would fight it.
            view.hostWindow()?.let {
                it.setDimAmount(0f)
                it.setWindowAnimations(0)
            }
            onDispose {}
        }
        if (brighten) FullBrightness()
        KeepScreenOn()
        val configuration = LocalConfiguration.current
        val turning = remember {
            long && configuration.orientation == Configuration.ORIENTATION_PORTRAIT &&
                configuration.smallestScreenWidthDp < ORIENTATION_IGNORED_FROM_DP
        }
        // Saved with the overlay, so an activity recreated while it shows gives back the orientation
        // it had before the overlay, rather than the landscape the overlay asked for.
        val original by rememberSaveable {
            mutableStateOf(if (long) view.context.activity()?.requestedOrientation else null)
        }
        DisposableEffect(view) {
            if (!long) return@DisposableEffect onDispose {}
            val activity = view.context.activity()
            val restore = original
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            onDispose {
                // An activity being recreated shows the overlay again, which keeps the screen turned.
                if (activity != null && restore != null && !activity.isChangingConfigurations) {
                    activity.requestedOrientation = restore
                }
            }
        }

        val scope = rememberCoroutineScope()
        // Where the code is between its source and the whole window moves on a spring, and how much
        // of the overlay shows fades on its own, so the fade never bounces with the geometry.
        // Both are saved, so an activity recreated while the overlay shows, as for a long code's turn,
        // goes on from as far as the overlay had come in rather than fading its backdrop in a second
        // time, and stays in once it is. There is no source to grow from by then.
        val growth = rememberSaveable(saver = ProgressSaver) { Animatable(0f) }
        val shown = rememberSaveable(saver = ProgressSaver) { Animatable(0f) }
        val backdrop = LocalBarBackdrop.current
        // What shows under the bars is the white backdrop as far as it has faded in, over what lies
        // under the window. Over another app, which cannot be seen, the backdrop alone is judged.
        fun under(bar: () -> Float): Float =
            if (backdrop.known) lerp(bar(), BACKDROP.brightness(), shown.value) else BACKDROP.brightness()
        ToneBars({ under { backdrop.statusBar() } }, { under { backdrop.navigationBar() } })
        val spatial = MaterialTheme.motionScheme.slowSpatialSpec<Float>()
        val effects = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
        var closing by remember { mutableStateOf(false) }
        // Asked again as the code heads back, so it returns into what stands for it by then.
        var home by remember { mutableStateOf(source()) }
        fun headBack() {
            home = source() ?: home
        }
        LaunchedEffect(Unit) {
            launch { shown.animateTo(1f, effects) }
            growth.animateTo(1f, spatial)
        }
        fun close() {
            if (closing) return
            closing = true
            headBack()
            scope.launch {
                launch { growth.animateTo(0f, spatial) }
                shown.animateTo(0f, effects)
                onDismiss()
            }
        }
        // Off while the overlay closes, since a gesture would take the code from the animation
        // carrying it back to its source.
        PredictiveBackHandler(enabled = !closing) { events ->
            try {
                headBack()
                events.collect { event -> growth.snapTo(1f - BACK_SHRINK * event.progress) }
                close()
            } catch (e: CancellationException) {
                // A tap that closes the overlay during a gesture ends the gesture too, and the code
                // goes on back to its source rather than springing back to full size.
                if (!closing) scope.launch { growth.animateTo(1f, spatial) }
                throw e
            }
        }

        var target by remember { mutableStateOf<Rect?>(null) }
        Box(Modifier.fillMaxSize()) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = shown.value }
                    .background(BACKDROP)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = ::close)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(OVERLAY_MARGIN),
                contentAlignment = Alignment.Center,
            ) {
                val codeModifier = Modifier
                    .onGloballyPositioned { target = it.boundsInWindow() }
                    .graphicsLayer {
                        val from = if (turning) null else home
                        val to = target
                        if (from == null || to == null || to.width <= 0f) return@graphicsLayer
                        val p = growth.value
                        val startX = from.width / to.width
                        // A long code is stretched to the window's shape anyway, so it grows from the
                        // source's own shape; any other keeps its shape all the way.
                        val startY = if (long && to.height > 0f) from.height / to.height else startX
                        scaleX = lerp(startX, 1f, p)
                        scaleY = lerp(startY, 1f, p)
                        translationX = lerp(from.center.x - to.center.x, 0f, p)
                        translationY = lerp(from.center.y - to.center.y, 0f, p)
                    }
                if (long) {
                    // Bars taller than the code is wide add nothing a reader needs.
                    PlainCode(code, codeModifier.size(maxWidth, minOf(maxHeight, maxWidth)), tall = true)
                } else {
                    // Sized to the code's own shape, so it grows from and back into the code it came from.
                    val aspect = code.width.toFloat() / code.height
                    val width = minOf(maxWidth, maxHeight * aspect)
                    PlainCode(code, codeModifier.size(width, width / aspect))
                }
            }
            Text(
                stringResource(R.string.code_tap_close),
                style = MaterialTheme.typography.labelMedium,
                // The backdrop is white in every theme.
                color = Color.Black.copy(alpha = 0.6f),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 8.dp)
                    .graphicsLayer { alpha = shown.value },
            )
        }
    }
}

/**
 * A code drawn on white in the area [modifier] gives it, with corners rounded to [shape] and [border]
 * of white kept around it: in the middle at the largest size its own shape fits, or, [tall], filling
 * the area inside the border. A tall code is stretched from the rows holding the code, so the white
 * above and below it in the drawing does not grow with its bars or rows, and its border, by default
 * [CODE_BORDER], takes their place. A card that should [wrap] the code takes the code's own shape,
 * border included, at the largest size the area allows, rather than the area's whole size. A tall
 * code is its drawing stretched rather than drawn again at that height, since a long code's bars
 * and rows read the same at any height and stretching them keeps their edges exact.
 *
 * Drawn larger than its pixels, a code keeps the edges of its modules sharp, since smoothing a few
 * pixels per module across a whole screen blurs every edge. From Android 13 it is drawn as
 * [SharpCode] samples it, so it also moves and scales smoothly by fractions of a pixel, as the
 * sheet under predictive back does; below that it is drawn unsmoothed. Drawn smaller, smoothing
 * keeps thin modules from dropping out. A [picture], a photographed code or one drawn with curves at
 * a size of its own, has no modules a pixel wide to keep sharp, so it is smoothed at any size.
 *
 * The size is read only while drawing, so an area that resizes on every frame draws the code again
 * without composing it again.
 */
@Composable
internal fun PlainCode(
    code: Bitmap,
    modifier: Modifier,
    shape: Shape = MaterialTheme.shapes.medium,
    tall: Boolean = false,
    picture: Boolean = false,
    border: Dp = if (tall) CODE_BORDER else 0.dp,
    wrap: Boolean = false,
) {
    val image = remember(code) { code.asImageBitmap() }
    val rows = remember(code, tall) { if (tall) inkedRows(code) else 0 until code.height }
    val wrapping = if (!wrap) {
        Modifier
    } else {
        Modifier.layout { measurable, constraints ->
            val edge = 2 * border.roundToPx()
            val fit = minOf(
                (constraints.maxWidth - edge).toFloat() / code.width,
                (constraints.maxHeight - edge).toFloat() / code.height,
            ).coerceAtLeast(0f)
            val width = constraints.constrainWidth((code.width * fit).roundToInt() + edge)
            val height = constraints.constrainHeight((code.height * fit).roundToInt() + edge)
            val placeable = measurable.measure(Constraints.fixed(width, height))
            layout(width, height) { placeable.place(0, 0) }
        }
    }
    Spacer(
        wrapping
            .then(modifier)
            .clip(shape)
            .background(Color.White)
            .drawBehind {
                val inset = border.toPx()
                val room = Size((size.width - 2 * inset).coerceAtLeast(0f), (size.height - 2 * inset).coerceAtLeast(0f))
                val shown = if (tall) {
                    room
                } else {
                    val fit = minOf(room.width / image.width, room.height / image.height)
                    Size(image.width * fit, image.height * fit)
                }
                // Whether a code is smoothed follows how wide its modules are drawn, which for a
                // tall code is its scale across, as it is stretched only in height.
                val scale = shown.width / image.width
                val left = ((size.width - shown.width) / 2).roundToInt()
                val top = ((size.height - shown.height) / 2).roundToInt()
                val width = shown.width.roundToInt()
                val height = shown.height.roundToInt()
                val rowCount = rows.last - rows.first + 1
                if (sharpCodes && !picture && scale >= 1f) {
                    drawIntoCanvas {
                        SharpCode.draw(it.nativeCanvas, code, rows.first, rowCount, left, top, width, height)
                    }
                } else {
                    drawImage(
                        image = image,
                        srcOffset = IntOffset(0, rows.first),
                        srcSize = IntSize(image.width, rowCount),
                        dstOffset = IntOffset(left, top),
                        dstSize = IntSize(width, height),
                        filterQuality = if (!picture && scale >= 1f) FilterQuality.None else FilterQuality.Medium,
                    )
                }
            },
    )
}

/**
 * The rows of [code] from the first to the last that hold any of the code, leaving out the white
 * above and below it; all of them when none does.
 */
private fun inkedRows(code: Bitmap): IntRange {
    val row = IntArray(code.width)
    fun inked(y: Int): Boolean {
        code.getPixels(row, 0, code.width, 0, y, code.width, 1)
        return row.any { it != android.graphics.Color.WHITE }
    }
    val first = (0 until code.height).firstOrNull { inked(it) } ?: return 0 until code.height
    return first..(code.height - 1 downTo first).first { inked(it) }
}
