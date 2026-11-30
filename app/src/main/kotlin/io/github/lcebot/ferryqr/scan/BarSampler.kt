package io.github.lcebot.ferryqr.scan

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import kotlin.math.min
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The picture under the system bars is sampled this often, enough for the icons over it to follow it. */
private const val BAR_SAMPLE_INTERVAL_MS = 250L

/** Points sampled across a strip, and down it; a strip's mean needs no more than a few dozen of its pixels. */
private const val SAMPLES_ACROSS = 32
private const val SAMPLES_DOWN = 4

/** The brightness of a colour from its gamma-encoded channels, 0 to 255, as a camera's luma plane holds it. */
internal fun luma(red: Int, green: Int, blue: Int): Int = (299 * red + 587 * green + 114 * blue) / 1000

/** The luma, 0 to 255, of the pixel at ([x], [y]) of whatever a [LumaAt] reads. */
internal fun interface LumaAt {
    fun at(x: Int, y: Int): Int
}

/** The camera's luma plane of [image], read in place by the buffer's own pixel positions. */
internal fun lumaPlane(image: ImageProxy): LumaAt {
    val plane = image.planes[0]
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    return LumaAt { x, y -> buffer.get(y * rowStride + x * pixelStride).toInt() and 0xFF }
}

/**
 * The mean of [luma], 0 to 255, at [across] by [down] points spread evenly over [region], which
 * must hold at least that many pixels each way. A few dozen points tell a region's brightness as
 * well as all its pixels would.
 */
internal fun meanLuma(region: Rect, across: Int, down: Int, luma: LumaAt): Int {
    var sum = 0L
    for (j in 0 until down) {
        val y = region.top + (2 * j + 1) * region.height() / (2 * down)
        for (i in 0 until across) {
            sum += luma.at(region.left + (2 * i + 1) * region.width() / (2 * across), y)
        }
    }
    return (sum / (across * down)).toInt()
}

/** The mean brightness of a strip [region] of what [luma] reads, 0 black to 1 white; null for an empty region. */
private fun stripMean(region: Rect, luma: LumaAt): Float? {
    if (region.isEmpty) return null
    return meanLuma(region, min(SAMPLES_ACROSS, region.width()), min(SAMPLES_DOWN, region.height()), luma) / 255f
}

/** The mean brightness of a strip [region] of this picture, 0 black to 1 white; null for an empty region. */
internal fun Bitmap.stripLuma(region: Rect): Float? = stripMean(region) { x, y ->
    val pixel = getPixel(x, y)
    luma(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel))
}

/**
 * Where the system bars lie over a view [viewWidth] by [viewHeight] pixels that a picture fills:
 * [statusBar], and [navigationBar] while it holds buttons, each in the view's pixels.
 */
data class BarStrips(val viewWidth: Float, val viewHeight: Float, val statusBar: RectF, val navigationBar: RectF?)

/**
 * The mean brightness of the picture under each system bar, 0 black to 1 white, or null where none
 * was sampled.
 */
data class BarLuma(val statusBar: Float?, val navigationBar: Float?)

/**
 * Samples the camera's picture under the system bars, so the icons on them can stay legible over it.
 * The screen sets the [strips] the bars cover in the viewfinder, and the analysis thread hands every
 * frame to [sample], which reads a few dozen pixels of the luma plane under each strip a few times a
 * second and publishes them as [luma].
 */
class BarSampler {
    /** Set by the screen whenever the bars or the viewfinder change, and read on the analysis thread. */
    @Volatile
    var strips: BarStrips? = null

    private val _luma = MutableStateFlow(BarLuma(null, null))
    val luma: StateFlow<BarLuma> = _luma.asStateFlow()

    /** When the picture was sampled last, which only the analysis thread follows. */
    private var sampledAt = 0L

    /**
     * Samples [image] unless it was sampled lately. The frame is turned and cut as the viewfinder
     * shows it, so each strip reads the part of the frame the screen shows under its bar.
     */
    fun sample(image: ImageProxy) {
        val asked = strips ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - sampledAt < BAR_SAMPLE_INTERVAL_MS) return
        sampledAt = now
        val upright = Upright(image)
        val plane = lumaPlane(image)
        fun under(strip: RectF?): Float? {
            if (strip == null) return null
            val shown = upright.shownIn(strip, asked.viewWidth, asked.viewHeight)
            if (shown.isEmpty) return null
            val region = upright.toBuffer(shown).apply { offset(upright.crop.left, upright.crop.top) }
            return stripMean(region, plane)
        }
        _luma.value = BarLuma(under(asked.statusBar), under(asked.navigationBar))
    }
}
