package org.velo.android.engine.ui

import android.graphics.Bitmap as AndroidBitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable

/**
 * A decoded raster image handle (or lightweight sub-rectangle [slice] of one) — registered
 * as the Velo native `Bitmap`.
 *
 * Decoded on the host from raw bytes (PNG/WebP/JPEG via `ui.bitmap(bytes)`), keeping pixel
 * memory off the Velo heap. Slices share the backing [AndroidBitmap] with zero pixel copies,
 * making spritesheets and tile atlases cheap. Coordinates in [slice] are in source pixels;
 * display sizing in `dp` lives on `Canvas.drawBitmap` and the `Image` widget.
 *
 * Programs never construct this directly — the public no-arg constructor exists only for
 * the native binder; real instances come from `ui.bitmap(bytes)` or [slice].
 */
class Bitmap {

    @JvmField
    @JvmSynthetic
    internal var androidBitmap: AndroidBitmap? = null

    @JvmField
    @JvmSynthetic
    internal var srcRect: Rect? = null

    /** Width in source pixels (0 if disposed or inert). */
    fun width(): Int {
        val r = srcRect
        if (r != null) return r.width()
        return androidBitmap?.width ?: 0
    }

    /** Height in source pixels (0 if disposed or inert). */
    fun height(): Int {
        val r = srcRect
        if (r != null) return r.height()
        return androidBitmap?.height ?: 0
    }

    /**
     * Return a lightweight view onto the sub-rectangle ([x],[y]) of size [w]×[h] in pixels
     * without copying pixel data. Composes when called on an existing slice.
     */
    fun slice(x: Int, y: Int, w: Int, h: Int): Bitmap {
        val bmp = androidBitmap ?: throw IllegalStateException("Bitmap is empty or disposed")
        val base = srcRect ?: Rect(0, 0, bmp.width, bmp.height)
        require(x >= 0 && y >= 0 && w > 0 && h > 0 && x <= base.width() && y <= base.height() && w <= base.width() - x && h <= base.height() - y) {
            "Bitmap slice ($x,$y,${w}x$h) out of bounds for ${base.width()}x${base.height()}"
        }
        val sub = Rect(base.left + x, base.top + y, base.left + x + w, base.top + y + h)
        return make(bmp, sub)
    }

    /** Drop this handle's reference to the backing pixel buffer. */
    fun dispose() {
        androidBitmap = null
        srcRect = null
    }

    @JvmSynthetic
    internal fun toDrawable(pixelated: Boolean): Drawable? {
        val bmp = androidBitmap ?: return null
        val rect = srcRect ?: Rect(0, 0, bmp.width, bmp.height)
        return SliceDrawable(bmp, rect, pixelated)
    }

    companion object {
        @JvmSynthetic
        internal fun decode(bytes: ByteArray): Bitmap {
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalArgumentException("Failed to decode bitmap (${bytes.size} bytes)")
            return make(decoded, null)
        }

        @JvmSynthetic
        internal fun make(bmp: AndroidBitmap, rect: Rect?): Bitmap = Bitmap().apply {
            androidBitmap = bmp
            srcRect = rect
        }
    }
}

/**
 * Drawable rendering a [Bitmap] (whole or sub-rect slice) with configurable filtering, so
 * the `Image` widget handles full bitmaps, spritesheet slices and pixel art identically.
 */
internal class SliceDrawable(
    private val bitmap: AndroidBitmap,
    private val src: Rect,
    pixelated: Boolean,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFilterBitmap = !pixelated
        isAntiAlias = !pixelated
    }

    var pixelated: Boolean = pixelated
        set(value) {
            field = value
            paint.isFilterBitmap = !value
            paint.isAntiAlias = !value
            invalidateSelf()
        }

    override fun draw(canvas: AndroidCanvas) {
        canvas.drawBitmap(bitmap, src, bounds, paint)
    }

    override fun getIntrinsicWidth(): Int = src.width()

    override fun getIntrinsicHeight(): Int = src.height()

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Required by Drawable on older API levels")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
