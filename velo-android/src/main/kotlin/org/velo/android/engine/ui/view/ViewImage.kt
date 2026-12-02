package org.velo.android.engine.ui.view

import android.widget.ImageView
import org.velo.android.engine.ui.Bitmap
import org.velo.android.engine.ui.SliceDrawable

/**
 * Image-widget operations for a [ViewState] wrapping an [ImageView] created by `ui.image`.
 */

internal fun ViewState.bitmap(bmp: Bitmap) {
    ui {
        val iv = av as? ImageView ?: return@ui
        val pixelated = (iv.drawable as? SliceDrawable)?.pixelated ?: false
        iv.setImageDrawable(bmp.toDrawable(pixelated))
    }
}

internal fun ViewState.scaleType(spec: String) {
    val st = when (spec) {
        "crop" -> ImageView.ScaleType.CENTER_CROP
        "fill" -> ImageView.ScaleType.FIT_XY
        "center" -> ImageView.ScaleType.CENTER
        "inside" -> ImageView.ScaleType.CENTER_INSIDE
        else -> ImageView.ScaleType.FIT_CENTER
    }
    ui { (av as? ImageView)?.scaleType = st }
}

internal fun ViewState.pixelated(on: Boolean) {
    ui {
        val iv = av as? ImageView ?: return@ui
        (iv.drawable as? SliceDrawable)?.pixelated = on
        iv.invalidate()
    }
}
