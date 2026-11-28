package io.github.lcebot.ferryqr.generate

import android.graphics.Bitmap
import java.lang.ref.WeakReference

/**
 * The drawings made of codes that were read, kept for the whole process, since a card is built again
 * for the same content whenever what it offers may change.
 */
object CodeDrawings {

    /**
     * A scan's way to WeChat and its card share one drawing of a 720 pixel square, and so do the
     * cards built again for it as an app's readiness changes or the language does.
     */
    private val minis = LastDrawing<String, Bitmap> { raw -> MiniCodeArt.draw(raw) }

    /** A history card built again keeps its code's drawing rather than drawing it anew. */
    private val redrawn = LastDrawing<Pair<String, String>, CodeDrawing> { (text, format) -> CodeDrawing.redraw(text, format) }

    /** The mini program code holding [raw], drawn as WeChat draws its codes, or null when none can hold it. */
    fun mini(raw: String): Bitmap? = minis.of(raw)

    /** [text] read in [format] drawn again as [CodeDrawing.redraw] draws it, or null when nothing can hold it. */
    fun redraw(text: String, format: String): CodeDrawing? = redrawn.of(text to format)
}

/**
 * The drawing [draw] made last, by the content it was made from. It is held weakly, so it goes once
 * nothing shows or hands it on.
 */
private class LastDrawing<K : Any, T : Any>(private val draw: (K) -> T?) {
    @Volatile
    private var last: Pair<K, WeakReference<T>>? = null

    fun of(key: K): T? {
        last?.let { (drawnFor, drawing) -> if (drawnFor == key) drawing.get()?.let { return it } }
        return draw(key)?.also { last = key to WeakReference(it) }
    }
}
