package com.gev.lite

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView
import kotlin.math.roundToInt

/**
 * A TextureView that measures itself to the video's aspect ratio.
 *
 * ExoPlayer renders directly into a TextureView and does not letterbox it. In
 * the old 240dp panel that was invisible because every stream happened to be
 * close to the panel's shape, but the Ops Wall and fullscreen viewer are much
 * taller than most feeds. This view keeps [aspectRatio] at the source shape and
 * lets the parent centre the resulting rectangle, so the feed is never
 * stretched.
 */
class AspectRatioTextureView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : TextureView(context, attrs, defStyleAttr) {

    private var aspectRatio = 0f

    fun setAspectRatio(width: Int, height: Int) {
        setAspectRatio(if (width > 0 && height > 0) width.toFloat() / height else 0f)
    }

    fun setAspectRatio(ratio: Float) {
        val safe = if (ratio.isFinite() && ratio > 0f) ratio else 0f
        if (aspectRatio == safe) return
        aspectRatio = safe
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (aspectRatio <= 0f) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val maxWidth = MeasureSpec.getSize(widthMeasureSpec)
        val maxHeight = MeasureSpec.getSize(heightMeasureSpec)
        if (maxWidth <= 0 || maxHeight <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }

        var width = maxWidth.toFloat()
        var height = width / aspectRatio
        if (height > maxHeight) {
            height = maxHeight.toFloat()
            width = height * aspectRatio
        }
        setMeasuredDimension(width.roundToInt(), height.roundToInt())
    }
}
