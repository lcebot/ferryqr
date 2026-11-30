package io.github.lcebot.ferryqr.scan

import android.graphics.Rect
import android.os.SystemClock
import androidx.camera.core.Camera
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** A suspected code whose longer side is below this share of the frame's shorter side is small. */
private const val SMALL_FILL = 0.2f

/** Share of the frame's shorter side the code should cover after zooming. */
private const val TARGET_FILL = 0.4f

/** Largest zoom change in one step, so a misread box cannot fling the view. */
private const val MAX_STEP = 2.5f

/** Digital zoom beyond this point loses more detail than it gains. */
private const val MAX_AUTO_ZOOM = 6f

/** Smaller changes are not worth the refocus they cause. */
private const val MIN_GAIN = 1.2f

/** How long a small code must stay in view before the first step. */
private const val SETTLE_MS = 250L

/** Pause after each step so the lens switch and autofocus can finish. */
private const val COOLDOWN_MS = 800L

/** Without any QR-like symbol for this long, an automatic zoom is undone. */
private const val RESET_AFTER_MS = 3000L

/** From this ratio on, an automatic zoom has to produce a result quickly or it is abandoned. */
private const val HIGH_ZOOM = 3f

/** How long an automatic zoom may stay at or above [HIGH_ZOOM] without a successful scan. */
private const val HIGH_ZOOM_TIMEOUT_MS = 4000L

/** Keeps the code this far inside the frame edge after a center zoom. */
private const val EDGE_MARGIN = 0.85f

private const val BASE_ZOOM = 1f

/**
 * Zooms the camera toward codes located but not yet read while they are small. On a logical
 * multi-camera the zoom ratio also drives the switch to the telephoto lens. A pinch hands the zoom
 * to the user until the next scan.
 *
 * [observe] runs on the analysis thread; the other methods run on the main thread. One lock guards
 * the state together with every zoom asked of the camera here, so a pinch or a new scan comes either
 * before a step, which then is not taken, or after it, which then has the last word.
 */
class AutoZoom(private val target: CameraTarget) {
    /** Why steps are off until the next scan. */
    private enum class Off {
        /** The user pinched, which hands the zoom to them. */
        USER,

        /** The camera did not follow the last step, so the WeChat detector is not held back for another. */
        STALLED,

        /** A high zoom produced no result in time and was undone. */
        GAVE_UP,
    }

    /**
     * The zoom this asked for last, [requested] at [stepAt], while the camera stays at it. [highSince]
     * is when the camera reached [HIGH_ZOOM] there, 0 while it is below.
     */
    private class Zoomed(val requested: Float, val stepAt: Long) {
        var highSince = 0L
    }

    private val camera: Camera? get() = target.camera

    private val lock = Any()

    /** The automatic zoom in place, which this undoes; null at the base zoom or at a zoom the user set. */
    private var zoomed: Zoomed? = null

    /** Why no step is taken until the next scan; null while steps may be taken. */
    private var off: Off? = null

    /**
     * The ratio asked of the camera last, by a step, a reset or a pinch, which a pinch multiplies;
     * the zoom state lags a step posted from the analysis thread. Null until this asks one of the
     * camera bound.
     */
    private var asked: Float? = null

    private var smallSince = 0L
    private var lastSeenAt = 0L

    init {
        // A camera bound anew starts at the base zoom, so nothing kept for the last one holds.
        target.onChange { synchronized(lock) { clearState() } }
    }

    /**
     * Returns null when zooming in is not expected to help. Otherwise it returns the factor by which
     * a step asked in this frame scales the frame about its centre, or 1 when none was, so the caller
     * can postpone the far more expensive WeChat detector until the zoom has run its course and keep
     * what it located where the step puts it. Throughout a step's cooldown it returns 1 whatever the
     * codes' size, since the lens may still be switching to the zoom asked.
     */
    fun observe(suspects: List<Rect>, frameWidth: Int, frameHeight: Int): Float? =
        synchronized(lock) { consider(suspects, frameWidth, frameHeight) }

    /** [observe], under [lock]. */
    private fun consider(suspects: List<Rect>, frameWidth: Int, frameHeight: Int): Float? {
        val cam = camera ?: return null
        val now = SystemClock.elapsedRealtime()
        val auto = zoomed

        if (auto != null && auto.timedOut(cam, now)) {
            ask(cam, BASE_ZOOM.coerceIn(cam))
            zoomed = null
            off = Off.GAVE_UP
            return null
        }

        if (suspects.isEmpty()) {
            smallSince = 0L
            if (auto != null && now - lastSeenAt > RESET_AFTER_MS) {
                ask(cam, BASE_ZOOM.coerceIn(cam))
                zoomed = null
            }
            return null
        }
        lastSeenAt = now
        if (off != null) return null
        // A step just taken is still running its course, whatever size the codes waiting are now given.
        if (auto != null && now - auto.stepAt < COOLDOWN_MS) return 1f

        val box = suspects.union()
        val fill = max(box.width(), box.height()) / min(frameWidth, frameHeight).toFloat()
        if (fill <= 0f || fill >= SMALL_FILL) {
            smallSince = 0L
            return null
        }

        val state = cam.cameraInfo.zoomState.value ?: return null
        val current = state.zoomRatio
        val ceiling = min(state.maxZoomRatio, MAX_AUTO_ZOOM)

        // A center zoom scales distances from the center, so an off-center code limits the gain.
        val halfWidth = frameWidth / 2f
        val halfHeight = frameHeight / 2f
        val reachX = max(abs(box.left - halfWidth), abs(box.right - halfWidth))
        val reachY = max(abs(box.top - halfHeight), abs(box.bottom - halfHeight))
        var factor = min(TARGET_FILL / fill, MAX_STEP)
        if (reachX > 0f) factor = min(factor, EDGE_MARGIN * halfWidth / reachX)
        if (reachY > 0f) factor = min(factor, EDGE_MARGIN * halfHeight / reachY)
        val target = min(current * factor, ceiling)
        if (target / current < MIN_GAIN) {
            smallSince = 0L
            return null
        }

        if (smallSince == 0L) smallSince = now
        if (now - smallSince < SETTLE_MS) return 1f
        if (auto != null && current < auto.requested * 0.9f) {
            off = Off.STALLED
            return null
        }

        ask(cam, target)
        zoomed = Zoomed(target, now)
        smallSince = 0L
        return target / current
    }

    /** Whether the camera has stayed at or above [HIGH_ZOOM] for longer than a result may take there. */
    private fun Zoomed.timedOut(cam: Camera, now: Long): Boolean {
        val ratio = cam.cameraInfo.zoomState.value?.zoomRatio ?: return false
        if (ratio < HIGH_ZOOM) {
            highSince = 0L
            return false
        }
        if (highSince == 0L) highSince = now
        return now - highSince > HIGH_ZOOM_TIMEOUT_MS
    }

    /**
     * Zooms by [factor] from the ratio asked last, as a pinch asks, which hands zoom control to the
     * user until the next scan starts. Returns whether the zoom passed a whole ratio, where logical
     * cameras tend to switch lenses.
     */
    fun pinch(factor: Float): Boolean {
        synchronized(lock) {
            val cam = camera ?: return false
            val state = cam.cameraInfo.zoomState.value ?: return false
            val previous = asked ?: state.zoomRatio
            val next = (previous * factor).coerceIn(state.minZoomRatio, state.maxZoomRatio)
            zoomed = null
            off = Off.USER
            ask(cam, next)
            return floor(next) != floor(previous)
        }
    }

    /** Returns to the base zoom when a new scan starts, unless the user set the zoom themselves. */
    fun reset() {
        synchronized(lock) {
            val cam = camera
            val auto = zoomed != null
            clearState()
            if (cam != null && auto) ask(cam, BASE_ZOOM.coerceIn(cam))
        }
    }

    /** Returns to the base zoom no matter who set the current one. */
    fun forceReset() {
        synchronized(lock) {
            clearState()
            camera?.let { ask(it, BASE_ZOOM.coerceIn(it)) }
        }
    }

    /** Asks the camera for [ratio] and keeps it as the ratio asked last. Called under [lock]. */
    private fun ask(cam: Camera, ratio: Float) {
        cam.cameraControl.setZoomRatio(ratio)
        asked = ratio
    }

    /** Called under [lock]. */
    private fun clearState() {
        zoomed = null
        off = null
        asked = null
        smallSince = 0L
        lastSeenAt = 0L
    }
}

/** Where a point at this coordinate shows once the camera zooms by [factor] about [center]. */
internal fun Float.zoomedAbout(center: Float, factor: Float): Float = center + (this - center) * factor

private fun Float.coerceIn(camera: Camera): Float {
    val state = camera.cameraInfo.zoomState.value ?: return this
    return coerceIn(state.minZoomRatio, state.maxZoomRatio)
}
