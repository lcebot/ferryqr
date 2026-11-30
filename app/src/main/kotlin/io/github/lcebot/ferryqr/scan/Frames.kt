package io.github.lcebot.ferryqr.scan

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import androidx.camera.core.ImageProxy
import io.github.lcebot.wxcode.LumaImage
import io.github.lcebot.wxcode.WxDecoder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

private const val MAX_STILL_SIDE = 3000

/** A region smaller than this is enlarged before a deep read, so its modules span several pixels. */
private const val MIN_REGION_SIDE = 400

/** A region narrower or shorter than this holds too few pixels to be read at all. */
private const val MIN_REGION_READ = 8

private const val MIN_REGION_PADDING = 48

/**
 * A whole frame held while it shows frozen on screen: a camera frame, or an image of up to 3000
 * pixels a side. Its owner releases it once, when whatever shows it has left the screen, its fade
 * included, since a picture of several megabytes would otherwise wait for the collector.
 */
class FrozenFrame(val bitmap: Bitmap) {
    private var released = false

    /**
     * [block] on the picture, off the main thread, or null once it was released. A release waits
     * for the block to end, so the picture is never recycled from under it.
     */
    fun <T> read(block: (Bitmap) -> T): T? = synchronized(this) { if (released) null else block(bitmap) }

    fun release() = synchronized(this) {
        released = true
        bitmap.recycle()
    }
}

/**
 * Where [Upright.gray] turns frames, kept from one frame to the next by the one thread that reads
 * them, since a new image for every frame would keep the garbage collector busy on the analysis
 * thread just while a code waits to be read. Its native image is made only once OpenCV is loaded.
 */
internal class UprightBuffer {
    var mat: Mat? = null

    /** Gives the native memory back at once rather than when the collector gets to it. */
    fun release() {
        mat?.release()
        mat = null
    }
}

/**
 * The room the mini program check and reader work in, kept from one look to the next by the thread
 * that looks, since new arrays for every look would keep the garbage collector busy on the analysis
 * thread just while a code waits to be read.
 */
internal class CheckScratch {
    private var luma = ByteArray(0)
    private var labels = IntArray(0)
    private var stats = IntArray(0)
    private var centroids = DoubleArray(0)
    private var hierarchy = IntArray(0)
    private var points: MatOfPoint2f? = null

    /** The mini program code reader, which keeps its own working room. */
    val decoder = WxDecoder()

    /**
     * Room for [size] grey pixels, an image's pixels copied out for the mini program code reader.
     * It grows only with the image and may be longer than asked for.
     */
    fun luma(size: Int): ByteArray {
        if (luma.size < size) luma = ByteArray(size)
        return luma
    }

    /**
     * Room for [size] component labels, which [MiniCodeCheck] reads out for every proposal it checks.
     * Like [luma], it grows only with the region and may be longer than asked for.
     */
    fun labels(size: Int): IntArray {
        if (labels.size < size) labels = IntArray(size)
        return labels
    }

    /** Room for [size] component statistics, read out with [labels] and grown alike. */
    fun stats(size: Int): IntArray {
        if (stats.size < size) stats = IntArray(size)
        return stats
    }

    /** Room for [size] component centroid coordinates, read out with [labels] and grown alike. */
    fun centroids(size: Int): DoubleArray {
        if (centroids.size < size) centroids = DoubleArray(size)
        return centroids
    }

    /**
     * Room for [size] contour hierarchy values, four to a contour, which [MiniCodeCheck] reads out at
     * once for every proposal it checks. It grows like [labels], and only ever to whole contours,
     * since OpenCV refuses room that ends partway through one.
     */
    fun hierarchy(size: Int): IntArray {
        if (hierarchy.size < size) hierarchy = IntArray(size)
        return hierarchy
    }

    /** The float points [MiniCodeCheck] turns each contour into for its enclosing circle. */
    fun points(): MatOfPoint2f = points ?: MatOfPoint2f().also { points = it }

    /** Gives the native memory back at once rather than when the collector gets to it. */
    fun release() {
        points?.release()
        points = null
    }
}

/**
 * The region of a picture [width] by [height] pixels that [part] of a view [viewWidth] by
 * [viewHeight] pixels shows, where the picture is drawn in the middle of the view at [scale]. It is
 * cut to the picture, so it is empty where [part] shows none of it.
 */
internal fun centredRegion(part: RectF, viewWidth: Float, viewHeight: Float, width: Int, height: Int, scale: Float): Rect {
    val left = (viewWidth - width * scale) / 2
    val top = (viewHeight - height * scale) / 2
    fun x(at: Float) = ((at - left) / scale).roundToInt().coerceIn(0, width)
    fun y(at: Float) = ((at - top) / scale).roundToInt().coerceIn(0, height)
    return Rect(x(part.left), y(part.top), x(part.right), y(part.bottom))
}

/**
 * How a camera frame turns upright, the way zxing-cpp reads it: its [crop] of the camera's buffer,
 * turned clockwise by [rotation] degrees. Every position the scanner works with is in the upright
 * picture, [width] by [height] pixels, and goes back into the buffer only through [toBuffer].
 */
internal class Upright(val crop: Rect, val rotation: Int) {
    constructor(image: ImageProxy) : this(image.cropRect, image.imageInfo.rotationDegrees)

    private val turned = rotation % 180 != 0
    val width = if (turned) crop.height() else crop.width()
    val height = if (turned) crop.width() else crop.height()

    /** OpenCV's turn of the crop into the upright picture; null when it is upright already. */
    private val coreRotation: Int? = when (rotation) {
        90 -> Core.ROTATE_90_CLOCKWISE
        180 -> Core.ROTATE_180
        270 -> Core.ROTATE_90_COUNTERCLOCKWISE
        else -> null
    }

    /**
     * Hands [at] the pixel of the crop, counted from its top left corner, that the upright pixel
     * ([u], [v]) was turned out of. Inline, so a lookup for every pixel of a region makes nothing.
     */
    inline fun toBuffer(u: Int, v: Int, at: (x: Int, y: Int) -> Unit) = when (rotation) {
        90 -> at(v, width - 1 - u)
        180 -> at(width - 1 - u, height - 1 - v)
        270 -> at(height - 1 - v, u)
        else -> at(u, v)
    }

    /**
     * The region of the upright picture that [part] of a view [viewWidth] by [viewHeight] pixels
     * shows, where the picture fills the view and is cut evenly on both sides where it overflows, as
     * the viewfinder shows it. [part] is in the view's pixels; the region may be empty.
     */
    fun shownIn(part: RectF, viewWidth: Float, viewHeight: Float): Rect =
        centredRegion(part, viewWidth, viewHeight, width, height, max(viewWidth / width, viewHeight / height))

    /** [region] of the upright picture as the region of the crop it was turned out of, counted from the crop's top left corner. */
    fun toBuffer(region: Rect): Rect {
        var x0 = 0
        var y0 = 0
        var x1 = 0
        var y1 = 0
        toBuffer(region.left, region.top) { x, y -> x0 = x; y0 = y }
        toBuffer(region.right - 1, region.bottom - 1) { x, y -> x1 = x; y1 = y }
        return Rect(min(x0, x1), min(y0, y1), max(x0, x1) + 1, max(y0, y1) + 1)
    }

    /**
     * The luma plane of [image] as the upright picture; null for a plane OpenCV cannot read in
     * place. Read straight from the camera's plane, it saves turning the frame into colour and back
     * into grey. Call it only once OpenCV is loaded, while the image is still open. What this
     * returns belongs to [into] and holds until the next frame is turned there.
     */
    fun gray(image: ImageProxy, into: UprightBuffer): Mat? = try {
        val plane = image.planes[0]
        // OpenCV reads a direct buffer in place, where the camera wrote it.
        val buffer = plane.buffer.takeIf { it.isDirect }
        if (buffer == null) {
            null
        } else {
            // The luma plane always has a pixel stride of one, but its rows may be padded, which the
            // step skips. Neither header copies a pixel, so the frame is copied only as it is turned.
            val whole = Mat(crop.bottom, crop.right, CvType.CV_8UC1, buffer, plane.rowStride.toLong())
            val cropped = whole.submat(crop.top, crop.bottom, crop.left, crop.right)
            val upright = into.mat ?: Mat().also { into.mat = it }
            try {
                val turn = coreRotation
                if (turn == null) cropped.copyTo(upright) else Core.rotate(cropped, upright, turn)
            } finally {
                cropped.release()
                whole.release()
            }
            upright
        }
    } catch (t: Throwable) {
        null
    }

    /** [image] as the upright picture in colour, so zxing-cpp's positions map onto it as they are. */
    fun bitmap(image: ImageProxy): Bitmap {
        val raw = image.toBitmap()
        val cropped = if (crop.left == 0 && crop.top == 0 && crop.width() == raw.width && crop.height() == raw.height) raw
        else Bitmap.createBitmap(raw, crop.left, crop.top, crop.width(), crop.height())
        // Each step leaves a whole frame behind, several megabytes, so it goes at once rather than
        // waiting for the collector several times a second.
        if (cropped !== raw) raw.recycle()
        if (rotation == 0) return cropped
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        // A turn by right angles moves every pixel onto another whole pixel, so filtering would only cost time.
        return Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, matrix, false).also {
            if (it !== cropped) cropped.recycle()
        }
    }

    /**
     * [region] of [image]'s upright picture, as [RegionSource.region] cuts it, read straight from
     * the luma plane: each pixel of the cut is looked up through [toBuffer], so neither the whole
     * frame nor a turned copy of it is ever made. Enlarging repeats pixels, which costs nothing
     * beyond the lookup and is enough for the reader until the engine is ready.
     */
    fun regionCrop(image: ImageProxy, region: Rect, enlarged: Boolean): RegionCrop? {
        val r = clipped(region, width, height) ?: return null
        val scale = if (enlarged) enlargement(r.width(), r.height()) else 1f
        val cutWidth = (r.width() * scale).toInt()
        val cutHeight = (r.height() * scale).toInt()
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val pixels = IntArray(cutWidth * cutHeight)
        var offset = 0
        for (y in 0 until cutHeight) {
            val v = r.top + (y / scale).toInt()
            for (x in 0 until cutWidth) {
                val u = r.left + (x / scale).toInt()
                toBuffer(u, v) { bufferX, bufferY -> offset = (crop.top + bufferY) * rowStride + (crop.left + bufferX) * pixelStride }
                val luma = buffer.get(offset).toInt() and 0xFF
                pixels[y * cutWidth + x] = (0xFF shl 24) or (luma shl 16) or (luma shl 8) or luma
            }
        }
        val cut = Bitmap.createBitmap(pixels, cutWidth, cutHeight, Bitmap.Config.ARGB_8888)
        return RegionCrop(cut, r.left, r.top, scale)
    }
}

/** This bitmap in grey, as an image the caller releases; call it only once OpenCV is loaded. */
private fun Bitmap.toGray(): Mat {
    val rgba = Mat()
    val gray = Mat()
    try {
        Utils.bitmapToMat(this, rgba)
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
    } catch (t: Throwable) {
        gray.release()
        throw t
    } finally {
        rgba.release()
    }
    return gray
}

/**
 * An upright frame or image that the WeChat detector and the mini program check look at, working in
 * [scratch]. It keeps the grey pixels the mini program code reader reads, copied once, and the mini
 * program codes already tried on it, so a deep pass that looks over a frame again after relocating
 * some of them does not decode those a second time.
 */
internal abstract class LookSource : RegionSource {
    abstract val scratch: CheckScratch

    /** The grey image, which stays the source's; null while there is none, as before OpenCV is loaded. */
    abstract fun gray(): Mat?

    private var lumaImage: LumaImage? = null
    private val tried = ArrayList<MiniCode>()

    /** The grey pixels for the mini program code reader; ask for them only once [gray] has an image. */
    fun luma(): LumaImage = lumaImage ?: checkNotNull(gray()).let { gray ->
        val pixels = scratch.luma(gray.cols() * gray.rows())
        gray.get(0, 0, pixels)
        LumaImage(pixels, gray.cols(), gray.rows())
    }.also { lumaImage = it }

    /** Whether [code] is the first mini program code tried in its place here, which counts it as tried. */
    fun firstTry(code: MiniCode): Boolean {
        val cell = code.cell()
        if (tried.any { it.cell() == cell }) return false
        tried += code
        return true
    }
}

/**
 * A camera frame upright, as [width] by [height] pixels. Its grey image for the detector and for
 * deep reads is read straight from the camera's luma plane, and the colour bitmap, which costs
 * several conversions of the whole frame, is made only for the steps that need colour: the frame
 * handed on with several codes to pick from, and the crop of a mini program code. Each is made at
 * most once, and the grey image lives in [buffer], which the next frame reuses. Only once the
 * WeChat engine is [ready] does the frame touch OpenCV; until then a deep read cuts its region from
 * the luma plane alone.
 */
internal class UprightFrame(
    private val image: ImageProxy,
    private val buffer: UprightBuffer,
    override val scratch: CheckScratch,
    val ready: Boolean,
) : LookSource() {
    val upright = Upright(image)
    override val width: Int get() = upright.width
    override val height: Int get() = upright.height

    private var bitmap: Bitmap? = null
    private var grayMat: Mat? = null
    private var grayTried = false

    /** The grey image made from the colour bitmap, which only this frame has and releases. */
    private var ownGray: Mat? = null

    /** Set once [bitmap] is handed on in a report of codes to pick from, which then owns it. */
    var handedOn = false

    fun bitmap(): Bitmap = bitmap ?: upright.bitmap(image).also { bitmap = it }

    /**
     * Null until OpenCV is loaded. A plane OpenCV cannot read in place has the grey image made from
     * the colour bitmap instead, which costs far more but is rare.
     */
    override fun gray(): Mat? {
        if (!grayTried) {
            grayTried = true
            grayMat = if (ready) upright.gray(image, buffer) ?: bitmapGray() else null
        }
        return grayMat
    }

    private fun bitmapGray(): Mat? = try {
        bitmap().toGray().also { ownGray = it }
    } catch (t: Throwable) {
        null
    }

    /** Cut from the grey image, or straight from the luma plane while there is no grey image. */
    override fun region(region: Rect, enlarged: Boolean): RegionCrop? {
        val gray = gray()
        return if (gray != null) gray.regionCrop(region, enlarged) else upright.regionCrop(image, region, enlarged)
    }

    fun recycle() {
        if (!handedOn) bitmap?.recycle()
        ownGray?.release()
    }
}

/**
 * A still image, looked at in grey and cut into regions for deep reads in colour. Closing it gives
 * back its grey image and its room at once.
 */
internal class StillLook(private val image: Bitmap) : LookSource(), AutoCloseable {
    override val width: Int get() = image.width
    override val height: Int get() = image.height
    override val scratch = CheckScratch()

    private var grayMat: Mat? = null

    /** Made on first use, so ask for it only once OpenCV is loaded. */
    override fun gray(): Mat = grayMat ?: image.toGray().also { grayMat = it }

    override fun region(region: Rect, enlarged: Boolean): RegionCrop? = image.regionCrop(region, enlarged)

    override fun close() {
        grayMat?.release()
        grayMat = null
        scratch.release()
    }
}

/** An upright frame or image of [width] by [height] pixels, whose regions deep reads cut out. */
internal interface RegionSource {
    val width: Int
    val height: Int

    /**
     * [region] on its own as a bitmap, enlarged when small if [enlarged], as zxing-cpp's deep read
     * needs; the WeChat decoder takes it at its own size, since it enlarges small codes itself. Null
     * when too little of the region lies in the source.
     */
    fun region(region: Rect, enlarged: Boolean): RegionCrop?
}

/**
 * Reads the code located at [region] of this source: zxing-cpp at full resolution first, which
 * costs a few milliseconds, then the WeChat decoder, far costlier, only when zxing-cpp read nothing
 * and [allowWeChat] says so. [allowWeChat] is asked only then, so a rate limit can count the tries.
 * The region is padded first, so the readers see the quiet zone around the symbol.
 */
internal fun RegionSource.deepRead(
    region: Rect,
    zxing: ZxingEngine,
    wechat: WeChatEngine,
    allowWeChat: () -> Boolean,
): List<Detection> {
    val padded = region.paddedWithin(width, height)
    val read = this.region(padded, enlarged = true)?.use { zxing.readRegion(it) }.orEmpty()
    if (read.isNotEmpty() || !allowWeChat()) return read
    return this.region(padded, enlarged = false)?.use { wechat.decode(it) }.orEmpty()
}

/** Padded so the decoders see the quiet zone around the symbol, within a [width] by [height] frame. */
private fun Rect.paddedWithin(width: Int, height: Int): Rect {
    val region = Rect(this)
    val pad = max(region.width(), region.height()) / 2 + MIN_REGION_PADDING
    region.inset(-pad, -pad)
    if (!region.intersect(0, 0, width, height)) region.set(0, 0, width, height)
    return region
}

/** The smallest box around every one of these; call it only on a list that holds one. */
internal fun List<Rect>.union(): Rect = Rect(first()).apply { for (i in 1 until size) union(this@union[i]) }

/**
 * A region of an upright frame or image as a bitmap of its own, [scale] times its size there, with
 * its top left corner at [left] and [top] there. What a reader finds in [image] goes back onto the
 * frame through [toFrame]. Closing it recycles [image].
 */
class RegionCrop(val image: Bitmap, private val left: Int, private val top: Int, private val scale: Float) : AutoCloseable {

    fun toFrame(found: Detection): Detection =
        found.copy(corners = found.corners.map { PointF(left + it.x / scale, top + it.y / scale) })

    override fun close() = image.recycle()
}

/** How much a deep read enlarges a region of [width] by [height] pixels. */
private fun enlargement(width: Int, height: Int): Float {
    val longest = max(width, height)
    return if (longest < MIN_REGION_SIDE) MIN_REGION_SIDE.toFloat() / longest else 1f
}

/** [region] clipped to a [width] by [height] image, or null when too little of it is left to read. */
private fun clipped(region: Rect, width: Int, height: Int): Rect? {
    val r = Rect(region)
    if (!r.intersect(0, 0, width, height) || r.width() < MIN_REGION_READ || r.height() < MIN_REGION_READ) return null
    return r
}

/**
 * [rect] of this bitmap as a bitmap of its own, which the caller recycles, enlarged or shrunk by
 * what [scale] gives for the part of [rect] that lies in the bitmap; null when none of it does.
 * Every crop goes through here, since the platform hands back the source itself for a cut that
 * covers all of it, and the source stays with whoever owns it.
 */
fun Bitmap.ownedCrop(rect: Rect, scale: (cut: Rect) -> Float = { 1f }): Bitmap? {
    val r = Rect(rect)
    if (!r.intersect(0, 0, width, height) || r.isEmpty) return null
    val factor = scale(r)
    // Scaled in the same pass as the cut, so no cut at the region's own size is made only to be
    // thrown away. Each side keeps at least a pixel, since a thin region shrunk would otherwise
    // round to none, which the platform refuses.
    val sizing = if (factor == 1f) {
        null
    } else {
        val w = (r.width() * factor).roundToInt().coerceAtLeast(1)
        val h = (r.height() * factor).roundToInt().coerceAtLeast(1)
        Matrix().apply { setScale(w.toFloat() / r.width(), h.toFloat() / r.height()) }
    }
    val cut = Bitmap.createBitmap(this, r.left, r.top, r.width(), r.height(), sizing, true)
    return if (cut === this) copy(Bitmap.Config.ARGB_8888, false) else cut
}

/** [region] of this colour image, as [RegionSource.region] cuts it. */
private fun Bitmap.regionCrop(region: Rect, enlarged: Boolean): RegionCrop? {
    val r = clipped(region, width, height) ?: return null
    val scale = if (enlarged) enlargement(r.width(), r.height()) else 1f
    val crop = ownedCrop(r) { scale } ?: return null
    return RegionCrop(crop, r.left, r.top, scale)
}

/**
 * [region] of this upright grey frame, as [RegionSource.region] cuts it. Only the region is turned
 * into a bitmap, which costs far less than turning the whole frame into colour.
 */
private fun Mat.regionCrop(region: Rect, enlarged: Boolean): RegionCrop? {
    val r = clipped(region, cols(), rows()) ?: return null
    val scale = if (enlarged) enlargement(r.width(), r.height()) else 1f
    val cut = submat(r.top, r.bottom, r.left, r.right)
    val sized = if (scale == 1f) cut else Mat()
    return try {
        if (sized !== cut) {
            Imgproc.resize(
                cut, sized,
                Size((r.width() * scale).toInt().toDouble(), (r.height() * scale).toInt().toDouble()),
                0.0, 0.0, Imgproc.INTER_LINEAR,
            )
        }
        val image = Bitmap.createBitmap(sized.cols(), sized.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(sized, image)
        RegionCrop(image, r.left, r.top, scale)
    } finally {
        if (sized !== cut) sized.release()
        cut.release()
    }
}

fun decodeStill(context: Context, uri: Uri): Bitmap? = try {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = max(info.size.width, info.size.height)
        if (longest > MAX_STILL_SIDE) {
            val scale = MAX_STILL_SIDE.toFloat() / longest
            decoder.setTargetSize(
                (info.size.width * scale).roundToInt().coerceAtLeast(1),
                (info.size.height * scale).roundToInt().coerceAtLeast(1),
            )
        }
    }
    // Wide gamut and HDR photos decode at twice the bytes per pixel, so the original goes at once.
    if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false).also { bitmap.recycle() }
} catch (e: Exception) {
    null
}
