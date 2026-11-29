package io.github.lcebot.ferryqr.scan

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.display.DisplayManager
import android.util.Size
import androidx.camera.camera2.interop.camera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.TorchState
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** 1080p keeps small and distant codes readable while zxing-cpp stays fast on the luma plane. */
private val TARGET_SIZE = Size(1920, 1080)

/**
 * Prefers a logical multi-camera, whose zoom ratio moves across the physical lenses, then the
 * camera closest to the main lens, then the widest zoom range.
 */
private fun ProcessCameraProvider.preferredBackCamera(): CameraSelector {
    val best = availableCameraInfos
        .filter { it.lensFacing == CameraSelector.LENS_FACING_BACK }
        .maxWithOrNull(
            compareBy<CameraInfo> { it.isLogicalMultiCameraSupported }
                .thenBy { -abs(ln(it.intrinsicZoomRatio)) }
                .thenBy { info -> info.zoomState.value?.let { it.maxZoomRatio / it.minZoomRatio } ?: 1f }
        )
    return best?.cameraSelector ?: CameraSelector.DEFAULT_BACK_CAMERA
}

/**
 * The preview and analysis as one session. Its one repeating capture callback hands each completed
 * capture, on the camera's thread, to [focus], which reads the camera's own exposure state and scene
 * change detection from it for a tapped focus, and to [captures], which tells when the picture
 * reaches the viewfinder.
 */
private fun sessionOf(preview: Preview, analysis: ImageAnalysis, focus: FocusController, captures: Captures): SessionConfig =
    SessionConfig.Builder(preview, analysis)
        .camera2Interop {
            repeatingCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    focus.onCaptureResult(result)
                    captures.onCapture()
                }
            }
        }
        .build()

/**
 * The bound session's completed captures, which tell when its picture reaches the viewfinder.
 * [onCapture] is called on the camera's thread.
 */
private class Captures {
    @Volatile
    private var next = CompletableDeferred<Unit>()

    fun onCapture() {
        next.complete(Unit)
    }

    /** Waits for a capture since the session was bound, or since the last [forget]. */
    suspend fun await() = next.await()

    /** Counts only the captures that follow, as for a camera that closed and opens again. */
    fun forget() {
        next = CompletableDeferred()
    }
}

/**
 * The camera the scanner's controls point at. Automatic zoom, focus and the torch all read it here,
 * and the binding that holds the camera sets and clears it, so a camera let go of leaves every
 * control at once. It is set and cleared on the main thread and read on any.
 */
class CameraTarget {
    @Volatile
    var camera: Camera? = null
        private set

    private val changes = ArrayList<() -> Unit>()

    /**
     * Runs [action] on the main thread whenever the camera changes, for a control that keeps state
     * of its own for the camera. Register while the scanner is built, before any camera binds.
     */
    fun onChange(action: () -> Unit) {
        changes += action
    }

    internal fun set(camera: Camera?) {
        if (this.camera === camera) return
        this.camera = camera
        changes.forEach { it() }
    }
}

/** Where the bound camera is, as the viewfinder over it shows. */
internal sealed interface CameraStatus {
    /**
     * Bound, being bound anew by a reset, or opening again after the scanner stopped, with its
     * picture not in view yet.
     */
    data object Connecting : CameraStatus

    /** Its picture is in view. */
    data object Live : CameraStatus

    /** Closed while the scanner is stopped, as when a page opens over it. */
    data object Stopped : CameraStatus

    /**
     * It cannot run: CameraX was out of reach, or the camera did not bind, did not open or failed
     * while it ran, which [wasLive] tells. Each failure is a value of its own, so one that follows
     * another is heard all the same.
     */
    class Failed(val wasLive: Boolean) : CameraStatus
}

/**
 * The bound camera's torch. [on] follows the camera's own torch state rather than the last request,
 * since the camera turns the torch off by itself when it closes, as it does whenever the scanner
 * leaves the screen.
 */
@Stable
class Torch internal constructor(private val target: CameraTarget) {
    /** Whether the bound camera has a flash unit to light, offered once its picture shows. */
    var available by mutableStateOf(false)
        internal set

    var on by mutableStateOf(false)
        internal set

    fun set(on: Boolean) {
        target.camera?.cameraControl?.enableTorch(on)
    }
}

/**
 * A reset asked of the camera, each one its own. [stillWanted] tells whether the camera on its way
 * out showed its picture, which the viewfinder then freezes on while the next one binds.
 */
internal class CameraReset(val stillWanted: Boolean)

/**
 * The scanner's camera, which the scanner owns across the screens made for it: the analysis thread
 * and [analyzer], which reads the frames there, autoZoom and [focus], which point the camera at
 * the codes it finds, the [torch], and the back camera bound with a preview and the analysis as one
 * session, which a reset binds anew. A screen binds the session for its own lifecycle and keeps the
 * surface the preview draws on; [status] tells it and the scanner where the camera is.
 *
 * The session bound last stays bound across a reset until the viewfinder hides its picture, so the
 * still a reset freezes on comes from it; it is let go as the next one binds, or by [release].
 */
@Stable
internal class ScannerCamera(zxing: ZxingEngine, wechat: WeChatEngine, report: (LiveReport) -> Unit) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val target = CameraTarget()
    private val autoZoom = AutoZoom(target)
    val focus = FocusController(target)
    val analyzer = LiveAnalyzer(zxing, wechat, autoZoom, focus, report)
    private val stills = StillTaker(analyzer)
    val torch = Torch(target)

    /** The bound camera's zoom ratio. */
    var zoom by mutableFloatStateOf(1f)
        private set

    private val _status = MutableStateFlow<CameraStatus>(CameraStatus.Connecting)

    /** Where the camera bound last is, which alone tells the viewfinder, the page and the scanner what it does. */
    val status: StateFlow<CameraStatus> = _status.asStateFlow()

    /**
     * Whether the bound camera's picture shows, the one time a tap, a pinch or the torch acts on
     * what the user sees. Between a reset and the next camera's first frame the viewfinder holds a
     * frozen still, where they would act on a camera the user cannot see.
     */
    val showing: Boolean get() = _status.value == CameraStatus.Live

    private val _resets = MutableStateFlow<CameraReset?>(null)

    /** The reset asked for last, for which the screen binds the camera anew; null before the first. */
    val resets: StateFlow<CameraReset?> = _resets.asStateFlow()

    /**
     * Whether the failure of the camera bound last has been reported, which it is once, until the
     * camera opens again or another binds. A camera that keeps failing while the scanner stops and
     * starts again is still one failure.
     */
    private var reported = false

    private val selector = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(TARGET_SIZE, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
        )
        .build()
    private lateinit var provider: ProcessCameraProvider

    /** The session bound last, until the next one binds or [release] unbinds it; a reset only retires it. */
    private var current: Binding? = null

    /**
     * One bound session: the camera bound for [owner]'s lifecycle with [analysis] and the preview as
     * [config], its [captures], and the observers and rotation listener that follow it. Binding it
     * points the controls at its camera.
     */
    private inner class Binding(
        val owner: LifecycleOwner,
        private val config: SessionConfig,
        private val analysis: ImageAnalysis,
        private val camera: Camera,
        val captures: Captures,
        context: Context,
        preview: Preview,
    ) {
        /** Set once the binding has let go of the camera, though its session may still be bound. */
        var retired = false
            private set

        private val stopTurning = followRotation(context, preview, analysis)
        private val stopObserving = observe()

        init {
            target.set(camera)
        }

        val hasFlash: Boolean get() = camera.cameraInfo.hasFlashUnit()

        /** Whether this is the binding the status follows, bound last and not retired. */
        val counts: Boolean get() = current === this && !retired

        private fun observe(): () -> Unit {
            val info = camera.cameraInfo
            val zoomObserver = Observer<ZoomState> { zoom = it.zoomRatio }
            val torchObserver = Observer<Int> { torch.on = it == TorchState.ON }
            // A camera that binds can still fail to open, as when another app holds it or a policy
            // disables it, and CameraX reports that here rather than from the binding. The camera
            // counts as running again once it opens: one that failed while its picture showed shows
            // it again, and one that failed before waits for its first frame. A passing error that
            // CameraX retries at once is not worth a message.
            val stateObserver = Observer<CameraState> { state ->
                val error = state.error
                if (error != null && error.code != CameraState.ERROR_OTHER_RECOVERABLE_ERROR) {
                    fail()
                } else if (state.type == CameraState.Type.OPEN) {
                    reported = false
                    val failed = _status.value as? CameraStatus.Failed
                    if (failed != null) _status.value = if (failed.wasLive) CameraStatus.Live else CameraStatus.Connecting
                }
            }
            info.zoomState.observe(owner, zoomObserver)
            info.torchState.observe(owner, torchObserver)
            info.cameraState.observe(owner, stateObserver)
            return {
                info.zoomState.removeObserver(zoomObserver)
                info.torchState.removeObserver(torchObserver)
                info.cameraState.removeObserver(stateObserver)
                torch.on = false
            }
        }

        /**
         * Lets go of the camera all but its session, which stays bound for the still over it: the
         * controls, the torch button included, let go of it, and its observers go, so a failure of
         * its own neither tells the page again nor stands for the camera bound next.
         */
        fun retire() {
            if (retired) return
            retired = true
            stopTurning()
            stopObserving()
            torch.available = false
            target.set(null)
        }

        /** Retires the binding and unbinds its session. */
        fun close() {
            retire()
            analysis.clearAnalyzer()
            provider.unbind(config)
        }
    }

    /**
     * Gets hold of CameraX, which fails, besides on a device without a back camera, when the camera
     * service or another app holds the camera in a way it cannot recover from; either way there is
     * no preview, the status turns [CameraStatus.Failed], and this returns false.
     */
    suspend fun connect(context: Context): Boolean {
        provider = try {
            ProcessCameraProvider.awaitInstance(context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail()
            return false
        }
        return true
    }

    /** Reports a failure, unless the one under way has been reported already. */
    private fun fail() {
        if (reported) return
        reported = true
        _status.value = CameraStatus.Failed(wasLive = _status.value == CameraStatus.Live)
    }

    /**
     * Binds a new session in place of the one bound last, for [owner]'s lifecycle and turned as the
     * display of [context] is, and returns whether the camera bound; one that cannot bind turns the
     * status [CameraStatus.Failed] at once. [onSurface] hears of each surface the preview asks to
     * draw on.
     */
    fun bind(owner: LifecycleOwner, context: Context, onSurface: (SurfaceRequest) -> Unit): Boolean {
        unbind()
        val preview = Preview.Builder().setResolutionSelector(selector).build()
        preview.setSurfaceProvider { onSurface(it) }
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(selector)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        analysis.setAnalyzer(executor, stills)
        val captures = Captures()
        val config = sessionOf(preview, analysis, focus, captures)
        provider.unbindAll()
        val started = try {
            provider.bindToLifecycle(owner, provider.preferredBackCamera(), config)
        } catch (e: Exception) {
            analysis.clearAnalyzer()
            fail()
            return false
        }
        current = Binding(owner, config, analysis, started, captures, context, preview)
        return true
    }

    /**
     * Follows the picture of the camera bound last into [status] until cancelled, as when the next
     * session binds: [CameraStatus.Live] as the picture reaches the viewfinder, and
     * [CameraStatus.Stopped] as the camera closes when its lifecycle stops, as when a page opens over
     * the scanner. The camera opens black as the scanner starts again, so it is
     * [CameraStatus.Connecting] until its first frame after.
     */
    suspend fun follow() {
        val binding = current ?: return
        var stopped = false
        binding.owner.lifecycle.currentStateFlow
            .map { it.isAtLeast(Lifecycle.State.STARTED) }
            .distinctUntilChanged()
            .collectLatest { running ->
                // A camera a reset has let go of says nothing of the camera bound next.
                if (!binding.counts) return@collectLatest
                if (!running) {
                    stopped = true
                    _status.value = CameraStatus.Stopped
                    return@collectLatest
                }
                if (stopped) {
                    // Captures from before the camera closed say nothing of the picture it opens with.
                    binding.captures.forget()
                    _status.value = CameraStatus.Connecting
                }
                binding.captures.await()
                if (binding.counts) {
                    _status.value = CameraStatus.Live
                    torch.available = binding.hasFlash
                }
            }
    }

    /**
     * The next frame in the camera's own orientation, for the still a reset freezes on, or null when
     * the camera sends none in time or the frame cannot be converted.
     */
    suspend fun takeShot(): Shot? = stills.take()

    /**
     * Zooms the bound camera by [factor], as a pinch asks, which hands the zoom to the user until
     * the next scan. Returns whether the zoom passed a whole ratio, where logical cameras tend to
     * switch lenses.
     */
    fun pinch(factor: Float): Boolean {
        if (!showing) return false
        val bound = target.camera ?: return false
        val state = bound.cameraInfo.zoomState.value ?: return false
        autoZoom.onUserZoom()
        val next = (state.zoomRatio * factor).coerceIn(state.minZoomRatio, state.maxZoomRatio)
        bound.cameraControl.setZoomRatio(next)
        return floor(next) != floor(state.zoomRatio)
    }

    /**
     * Points the camera as a new scan starts: back at the base zoom, which with [force] it returns to
     * even from a zoom the user set, and focusing by itself again.
     */
    fun startScan(force: Boolean) {
        if (force) autoZoom.forceReset() else autoZoom.reset()
        focus.reset()
    }

    /**
     * Binds the camera anew. The camera on its way out is retired at once, so its controls go and
     * a tap or pinch meanwhile does nothing, while its session stays bound for the still over it.
     * The status is [CameraStatus.Connecting] from here until the next camera shows its picture.
     */
    fun requestReset() {
        val stillWanted = _status.value == CameraStatus.Live
        current?.retire()
        startOver()
        _resets.value = CameraReset(stillWanted)
    }

    /** Unbinds the session bound last, when it was bound for [owner]. */
    fun release(owner: LifecycleOwner) {
        if (current?.owner === owner) unbind()
    }

    private fun unbind() {
        current?.close()
        current = null
        // A preview started again reads the status from scratch, not what the last session reached.
        startOver()
    }

    /** The camera that follows starts with no failure reported and its picture not in view yet. */
    private fun startOver() {
        reported = false
        _status.value = CameraStatus.Connecting
    }

    /** Lets the analysis thread go once the frame it reads is done, as the scanner goes. */
    fun close() {
        // Queued behind the frame being analysed, so the buffer goes only once nothing reads it.
        executor.execute { analyzer.release() }
        executor.shutdown()
    }
}

/**
 * Keeps [preview] and [analysis] turned as the display [context] shows on is turned, until the
 * function returned is called. A quarter turn makes the activity again, which binds anew, but a half
 * turn, as from landscape to reverse landscape, changes no configuration, and would otherwise leave
 * the frames upside down against the screen and every mark on a code mirrored through the centre.
 * The display is followed as CameraX's rotation guide does.
 */
private fun followRotation(context: Context, preview: Preview, analysis: ImageAnalysis): () -> Unit {
    val displays = context.getSystemService(DisplayManager::class.java) ?: return {}
    // A context of no display has no turn to follow.
    val shownOn = try {
        context.display.displayId
    } catch (e: UnsupportedOperationException) {
        null
    } ?: return {}
    fun turn() {
        val rotation = displays.getDisplay(shownOn)?.rotation ?: return
        preview.targetRotation = rotation
        analysis.targetRotation = rotation
    }
    val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit

        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId == shownOn) turn()
        }
    }
    turn()
    // Without a handler, the listener runs on the looper of the main thread, which binds the session.
    displays.registerDisplayListener(listener, null)
    return { displays.unregisterDisplayListener(listener) }
}
