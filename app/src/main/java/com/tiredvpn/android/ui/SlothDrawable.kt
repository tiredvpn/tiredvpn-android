package com.tiredvpn.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable
import com.tiredvpn.android.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Original sloth_connecting.mp4 frames 24, 26, …, 238, tiled in 12 columns. */
internal class SlothDrawable : Drawable() {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        // Key out the olive backdrop without clipping the arms during the stretch.
        colorFilter = ColorMatrixColorFilter(floatArrayOf(
            1f, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f,
            16f, -16f, 0f, 1f, 0f
        ))
    }
    private val source = Rect()
    private var atlas: Bitmap? = null
    private var position = 0f
    private var sleeping: Bitmap? = null
    private var awake: Bitmap? = null

    fun prepare(context: Context) {
        sleeping = BitmapFactory.decodeResource(context.resources, R.drawable.sloth_disconnected)
        awake = BitmapFactory.decodeResource(context.resources, R.drawable.sloth_connected)
    }

    suspend fun load(context: Context) {
        // One 17 MiB decode instead of repeatedly seeking the video on first launch.
        atlas = withContext(Dispatchers.Default) {
            BitmapFactory.decodeResource(context.resources, R.raw.sloth_motion, BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = Bitmap.Config.RGB_565
            })
        }
        invalidateSelf()
    }

    fun seek(progress: Float) {
        position = progress.coerceIn(0f, 1f)
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val sheet = atlas
        if (sheet == null || sheet.width > canvas.maximumBitmapWidth || sheet.height > canvas.maximumBitmapHeight) {
            val pose = (if (position < .5f) sleeping else awake) ?: return
            canvas.drawBitmap(pose, null, bounds, paint)
            return
        }
        val index = position * 107
        val base = index.toInt()
        drawFrame(canvas, sheet, base)
        if (index > base) {
            val alpha = paint.alpha
            paint.alpha = ((index - base) * alpha).toInt()
            drawFrame(canvas, sheet, base + 1)
            paint.alpha = alpha
        }
    }

    private fun drawFrame(canvas: Canvas, sheet: Bitmap, index: Int) {
        val x = index % 12 * 288
        val y = index / 12 * 288
        source.set(x, y, x + 288, y + 288)
        canvas.drawBitmap(sheet, source, bounds, paint)
    }

    override fun getIntrinsicWidth() = 288
    override fun getIntrinsicHeight() = 288
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    @Deprecated("Drawable opacity")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
