@file:Suppress("DEPRECATION")

package io.github.lcebot.ferryqr.hook

import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.hardware.Camera
import android.media.Image
import android.os.SystemClock
import com.google.zxing.BarcodeFormat
import io.github.lcebot.ferryqr.generate.CodeGenerator
import io.github.lcebot.ferryqr.generate.CodeType
import java.nio.ByteBuffer
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min

/**
 * How long an armed feed waits to feed its first frame, while the scanner's camera starts and a
 * picture is decoded.
 */
private const val WAIT_MS = 8_000L

/** How long frames are replaced once the first one was; a scanner reads a clean code in far less. */
private const val FEED_MS = 3_000L

/** The symbol's share of the frame's shorter side, small enough to sit inside any scan window. */
private const val CODE_FRACTION = 0.6f

/** A picture carries a margin around its code, so it may take a little more of the frame. */
private const val PICTURE_FRACTION = 0.75f

private const val DARK: Byte = 0
private const val LIGHT: Byte = -1

/** Mid-range chroma makes the frame plain grey for anything that converts it to colour. */
private const val NEUTRAL_CHROMA: Byte = -128

/**
 * Replaces the luma of a supported app's camera frames with the handed-off code for a few seconds,
 * so its scanner reads exactly that one code at once: no aiming, and no choice between several
 * codes. Text is drawn as a QR code by FerryQR's own [CodeGenerator]; a code that is not a QR
 * code arrives as a picture, either the region of a code FerryQR could not read or a mini program
 * code drawn again from what it read. Either is centred on a white frame.
 */
internal object FrameFeed {

    private data class Geometry(val width: Int, val height: Int, val rowStride: Int, val length: Int)

    /** A Camera1 preview frame: its luma plane, and the size of the whole frame with chroma. */
    private data class Preview(val luma: Geometry, val frameSize: Int)

    /**
     * What a camera's parameters said for callback buffers of [bufferSize] bytes, null when its
     * frames cannot be fed. A new buffer size, as after the preview size changed, asks again.
     */
    private class PreviewAnswer(val bufferSize: Int, val preview: Preview?)

    private sealed interface Source {
        /** The luma plane showing the code, or null when there is nothing to show after all. */
        fun render(g: Geometry): ByteArray?
    }

    /**
     * What one handoff feeds. Its frames are drawn as the camera delivers them, on the thread the app
     * has it deliver on, which with the old camera API is often the app's main thread; so the costly
     * part, decoding a picture, runs on a thread of its own from the moment the handoff is armed.
     * The feed window starts with the first frame fed, so time spent waiting for the camera or the
     * picture does not shorten it.
     */
    private class Session(private val source: Source, private val expiresAt: Long) {
        /** When the feed window ends, or 0 until a frame is first fed. */
        @Volatile
        private var feedUntil = 0L
        private val lumas = ConcurrentHashMap<Geometry, ByteArray>()
        private val buffers = ConcurrentHashMap<Geometry, ByteBuffer>()

        /** Whether frames may still be fed: while the first is awaited, then for the feed window. */
        fun live(now: Long): Boolean = when (val until = feedUntil) {
            0L -> now <= expiresAt
            else -> now <= until
        }

        /**
         * Null when the source has nothing to show yet, or ever, which leaves the camera's frame as
         * it is and the feed window unstarted.
         */
        fun luma(g: Geometry): ByteArray? =
            (lumas[g] ?: source.render(g)?.let { lumas.putIfAbsent(g, it) ?: it })?.also {
                if (feedUntil == 0L) feedUntil = SystemClock.uptimeMillis() + FEED_MS
            }

        /** Direct, like the camera's own buffers, for native readers that take its address. */
        fun buffer(g: Geometry): ByteBuffer? = buffers[g] ?: luma(g)?.let { luma ->
            val made = ByteBuffer.allocateDirect(g.length).apply { put(luma); rewind() }
            buffers.putIfAbsent(g, made) ?: made
        }
    }

    /** A QR symbol, one entry per module, scaled up by whole pixels so module edges stay sharp. */
    private class Symbol(private val modules: Int, private val dark: BooleanArray) : Source {
        override fun render(g: Geometry): ByteArray {
            val out = ByteArray(g.length)
            out.fill(LIGHT)
            val scale = ((min(g.width, g.height) * CODE_FRACTION).toInt() / modules).coerceAtLeast(1)
            val left = (g.width - modules * scale) / 2
            val top = (g.height - modules * scale) / 2
            for (my in 0 until modules) {
                for (mx in 0 until modules) {
                    if (!dark[my * modules + mx]) continue
                    val x = left + mx * scale
                    if (x < 0 || x + scale > g.width) continue
                    for (dy in 0 until scale) {
                        val y = top + my * scale + dy
                        if (y < 0 || y >= g.height) continue
                        val start = y * g.rowStride + x
                        if (start + scale <= g.length) out.fill(DARK, start, start + scale)
                    }
                }
            }
            return out
        }
    }

    /**
     * A picture handed off as [jpeg], shown in grayscale and scaled bilinearly since it is a photo
     * rather than a grid of modules. It is decoded on a thread of its own as soon as it is made, so
     * the decoding and its garbage fall neither on the app's main thread, which answers the handoff
     * and may deliver the camera's frames, nor into the feed window.
     */
    private class Picture(jpeg: ByteArray) : Source {
        private class Gray(val width: Int, val height: Int, val luma: ByteArray)

        /**
         * Null until the decoding is done, and for good when it fails, so frames pass unchanged
         * meanwhile.
         */
        @Volatile
        private var gray: Gray? = null

        init {
            thread(isDaemon = true, name = "FerryQR picture") { gray = decode(jpeg) }
        }

        private fun decode(jpeg: ByteArray): Gray? = try {
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            if (bitmap == null) {
                HookLog.w("handed-off picture cannot be decoded")
                null
            } else {
                val w = bitmap.width
                val h = bitmap.height
                val pixels = IntArray(w * h)
                bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                bitmap.recycle()
                // BT.601 luma, the weights camera YUV uses.
                val luma = ByteArray(w * h) { i ->
                    val p = pixels[i]
                    ((77 * ((p shr 16) and 0xFF) + 150 * ((p shr 8) and 0xFF) + 29 * (p and 0xFF)) shr 8).toByte()
                }
                Gray(w, h, luma)
            }
        } catch (t: Throwable) {
            // Kept as no picture, so a failure is logged once and never thrown into the app.
            HookLog.w("handed-off picture cannot be decoded", t)
            null
        }

        override fun render(g: Geometry): ByteArray? {
            val picture = gray ?: return null
            val width = picture.width
            val height = picture.height
            val luma = picture.luma
            val out = ByteArray(g.length)
            out.fill(LIGHT)
            val scale = min(g.width, g.height) * PICTURE_FRACTION / max(width, height)
            val w = (width * scale).toInt()
            val h = (height * scale).toInt()
            val left = (g.width - w) / 2
            val top = (g.height - h) / 2
            for (y in 0 until h) {
                val sy = ((y + 0.5f) / scale - 0.5f).coerceIn(0f, (height - 1).toFloat())
                val y0 = sy.toInt()
                val y1 = min(y0 + 1, height - 1)
                val fy = sy - y0
                val row = (top + y) * g.rowStride + left
                for (x in 0 until w) {
                    val sx = ((x + 0.5f) / scale - 0.5f).coerceIn(0f, (width - 1).toFloat())
                    val x0 = sx.toInt()
                    val x1 = min(x0 + 1, width - 1)
                    val fx = sx - x0
                    val a = (luma[y0 * width + x0].toInt() and 0xFF) * (1 - fx) + (luma[y0 * width + x1].toInt() and 0xFF) * fx
                    val b = (luma[y1 * width + x0].toInt() and 0xFF) * (1 - fx) + (luma[y1 * width + x1].toInt() and 0xFF) * fx
                    val i = row + x
                    if (i < g.length) out[i] = (a * (1 - fy) + b * fy).toInt().toByte()
                }
            }
            return out
        }
    }

    @Volatile
    private var session: Session? = null
    private val previews = WeakHashMap<Camera, PreviewAnswer>()
    private val substitutes = WeakHashMap<Any, ByteBuffer>()

    /**
     * Feeds either a QR code of [text] or the JPEG [image]. Returns whether frames will be fed;
     * false when the text does not fit a QR code or the picture's header does not read as an image.
     * A picture is decoded only after this returns, so one whose header reads but whose pixels then
     * cannot be decoded returns true and feeds nothing, which only the log tells.
     */
    fun arm(text: String?, image: ByteArray?): Boolean {
        val source = when {
            text != null -> symbol(text)
            image != null -> picture(image)
            else -> null
        } ?: return false
        // A preview size changed since the last handoff, with buffers of the same size, is read again.
        synchronized(previews) { previews.clear() }
        session = Session(source, SystemClock.uptimeMillis() + WAIT_MS)
        return true
    }

    /**
     * The QR code of [text] with its quiet zone, read straight from the encoder: this runs on the
     * app's main thread, so no bitmap is drawn and no other format is tried.
     */
    private fun symbol(text: String): Source? {
        val matrix = CodeGenerator.encode(text, BarcodeFormat.QR_CODE) ?: return null
        val quiet = CodeType.QR.quietZone
        val modules = matrix.width + 2 * quiet
        val dark = BooleanArray(modules * modules)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                if (matrix[x, y]) dark[(y + quiet) * modules + x + quiet] = true
            }
        }
        return Symbol(modules, dark)
    }

    /**
     * The picture of [jpeg], once its header reads as an image. This runs on the app's main thread,
     * so only the header is read here, and the pixels are decoded on the picture's own thread.
     */
    private fun picture(jpeg: ByteArray): Source? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        return if (bounds.outWidth > 0 && bounds.outHeight > 0) Picture(jpeg) else null
    }

    /** The armed session while it may still feed frames, letting it go once it may not. */
    private fun active(): Session? {
        val s = session ?: return null
        if (s.live(SystemClock.uptimeMillis())) return s
        synchronized(this) { if (session === s) session = null }
        return null
    }

    fun onPreviewFrame(data: ByteArray?, camera: Camera?) {
        if (data == null || camera == null) return
        val s = active() ?: return
        try {
            val preview = preview(camera, data.size) ?: return
            val luma = s.luma(preview.luma) ?: return
            System.arraycopy(luma, 0, data, 0, luma.size)
            // Callback buffers may be allocated larger than the frame; the rest is not image data.
            data.fill(NEUTRAL_CHROMA, luma.size, preview.frameSize)
        } catch (t: Throwable) {
            HookLog.w("preview frame feed failed", t)
        }
    }

    /**
     * The frame layout of [camera] for a callback buffer of [bufferSize] bytes, or null when it cannot
     * be fed. Either answer is kept, so the camera's parameters, an IPC parsed from a string, are
     * asked once per buffer size in each handoff rather than on every frame.
     */
    private fun preview(camera: Camera, bufferSize: Int): Preview? {
        synchronized(previews) { previews[camera] }?.takeIf { it.bufferSize == bufferSize }?.let { return it.preview }
        val parameters = camera.parameters
        val size = parameters.previewSize
        val w = size?.width ?: 0
        val h = size?.height ?: 0
        val laidOut = if (size == null) null else when (parameters.previewFormat) {
            ImageFormat.NV21 -> Preview(Geometry(w, h, w, w * h), w * h * 3 / 2)
            // Both YV12 strides are aligned to 16 bytes, the chroma one to half the luma stride.
            ImageFormat.YV12 -> {
                val stride = align16(w)
                Preview(Geometry(w, h, stride, stride * h), stride * h + align16(stride / 2) * h)
            }
            else -> null
        }
        // A buffer at least as large as the frame is fine: a common pattern allocates a byte or so more.
        val preview = laidOut?.takeIf { it.frameSize <= bufferSize }
        if (preview == null) {
            HookLog.w("unexpected preview frame: format ${parameters.previewFormat}, ${w}x$h, $bufferSize bytes")
        }
        synchronized(previews) { previews[camera] = PreviewAnswer(bufferSize, preview) }
        return preview
    }

    /**
     * Camera2 buffers are mapped from the camera's own memory and may not be writable, so the luma
     * plane is not written; its getBuffer returns a copy holding the code instead.
     */
    fun onImage(image: Image) {
        if (session == null || image.format != ImageFormat.YUV_420_888) return
        val s = active() ?: return
        try {
            val plane = image.planes.firstOrNull() ?: return
            if (plane.pixelStride != 1 || !CameraHooks.watchPlane(plane.javaClass)) return
            val g = Geometry(image.width, image.height, plane.rowStride, plane.buffer.capacity())
            val substitute = s.buffer(g)?.duplicate() ?: return
            synchronized(substitutes) { substitutes[plane] = substitute }
        } catch (t: Throwable) {
            HookLog.w("image feed failed", t)
        }
    }

    /** The buffer to return from [plane]'s getBuffer, or null to return its own. */
    fun substitute(plane: Any?): ByteBuffer? {
        if (plane == null) return null
        return synchronized(substitutes) { substitutes[plane] }
    }

    private fun align16(value: Int) = (value + 15) and 15.inv()
}
