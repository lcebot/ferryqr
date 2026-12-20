package io.github.lcebot.ferryqr.ui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Samples a code drawn one pixel per module, magnified, as its own colour inside each module and
 * blends only across the pixel where two modules meet, which is where a module edge falls between
 * pixels. The blend runs from half a drawn pixel before the edge to half a pixel after it, so with
 * module edges on pixel edges every pixel takes exactly one module, as unsmoothed drawing gives.
 * Unlike unsmoothed drawing, what it draws changes smoothly as the code moves or scales by
 * fractions of a pixel, as under predictive back or a turn, where each pixel would otherwise jump
 * from one module to the next and the modules would flicker between widths.
 *
 * [origin] is where the drawing starts, [scale] how many drawn pixels a code pixel takes across and
 * down, and [top] the first row of the code drawn.
 */
private const val SHARP_SAMPLING = """
uniform shader code;
uniform float2 origin;
uniform float2 scale;
uniform float top;

half4 main(float2 p) {
    float2 t = (p - origin) / scale + float2(0.0, top);
    float2 seam = floor(t + 0.5);
    t = seam + clamp((t - seam) * scale, -0.5, 0.5);
    return code.eval(t);
}
"""

/** Whether codes can be drawn through [SharpCode], which needs Android 13. */
internal val sharpCodes: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

/**
 * Draws codes one pixel per module, magnified, through [SHARP_SAMPLING], compiled once for the
 * whole app. Codes are drawn on the main thread only, and a draw records the shader as its figures
 * and its code stand then, so each draw sets its own without touching those recorded before.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object SharpCode {
    private val shader = RuntimeShader(SHARP_SAMPLING)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = this@SharpCode.shader }

    /** The code the shader reads, so drawing the same code again keeps its input. */
    private var input: Bitmap? = null

    /**
     * Draws [code]'s rows from [firstRow], [rows] of them, its whole width, into the [width] by
     * [height] pixels at [left] and [top].
     */
    fun draw(canvas: Canvas, code: Bitmap, firstRow: Int, rows: Int, left: Int, top: Int, width: Int, height: Int) {
        if (code !== input) {
            input = code
            val pixels = BitmapShader(code, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            // Linear, so a pixel on a module edge blends the two modules the shader picks out.
            pixels.filterMode = BitmapShader.FILTER_MODE_LINEAR
            shader.setInputShader("code", pixels)
        }
        shader.setFloatUniform("origin", left.toFloat(), top.toFloat())
        shader.setFloatUniform("scale", width.toFloat() / code.width, height.toFloat() / rows)
        shader.setFloatUniform("top", firstRow.toFloat())
        canvas.drawRect(left.toFloat(), top.toFloat(), (left + width).toFloat(), (top + height).toFloat(), paint)
    }
}
