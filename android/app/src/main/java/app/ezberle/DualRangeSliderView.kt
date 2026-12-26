package app.ezberle

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Ultra-lightweight zero-dependency dual-thumb range slider.
 * Pre-allocates all Paint objects so onDraw() performs zero heap allocations (locked 120fps).
 */
class DualRangeSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onRangeChanged: ((startSec: Long, endSec: Long, fromUser: Boolean) -> Unit)? = null

    private var maxSec: Long = 60L
    private var startSec: Long = 0L
    private var endSec: Long = 60L

    private val density = resources.displayMetrics.density
    private val trackHeightPx = 4f * density
    private val thumbRadiusPx = 9.5f * density
    private val thumbStrokePx = 2.2f * density
    private val touchSlopRadiusPx = 28f * density

    private val trackBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.surface_muted)
        style = Paint.Style.FILL
    }
    private val trackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.rose_primary)
        style = Paint.Style.FILL
    }
    private val thumbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.surface)
        style = Paint.Style.FILL
    }
    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.rose_primary)
        style = Paint.Style.STROKE
        strokeWidth = thumbStrokePx
    }

    private var activeThumb = THUMB_NONE
    private var startThumbScale = 1f
    private var endThumbScale = 1f
    private var scaleAnim: ValueAnimator? = null
    private val easeOut = DecelerateInterpolator()

    fun setDuration(durationSec: Long) {
        maxSec = max(1L, durationSec)
        startSec = 0L
        endSec = maxSec
        invalidate()
    }

    fun setRange(start: Long, end: Long) {
        val s = start.coerceIn(0L, max(0L, maxSec - 1L))
        val e = end.coerceIn(min(maxSec, s + 1L), maxSec)
        if (s != startSec || e != endSec) {
            startSec = s
            endSec = e
            invalidate()
        }
    }

    fun getStartSec(): Long = startSec
    fun getEndSec(): Long = endSec

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (40f * density).toInt() + paddingTop + paddingBottom
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    private fun trackLeft(): Float = paddingLeft + thumbRadiusPx * 1.3f
    private fun trackRight(): Float = width - paddingRight - thumbRadiusPx * 1.3f

    private fun secToX(sec: Long): Float {
        val left = trackLeft()
        val span = max(1f, trackRight() - left)
        return left + (sec.toFloat() / maxSec.toFloat()) * span
    }

    private fun xToSec(x: Float): Long {
        val left = trackLeft()
        val span = max(1f, trackRight() - left)
        val frac = ((x - left) / span).coerceIn(0f, 1f)
        return (frac * maxSec.toFloat()).roundToLong()
    }

    override fun onDraw(canvas: Canvas) {
        val left = trackLeft()
        val right = trackRight()
        if (right <= left) return

        val cy = height * 0.5f
        val halfTrack = trackHeightPx * 0.5f
        val sx = secToX(startSec)
        val ex = secToX(endSec)

        // Inactive track
        canvas.drawRoundRect(left, cy - halfTrack, right, cy + halfTrack, halfTrack, halfTrack, trackBgPaint)
        // Active range fill
        canvas.drawRoundRect(sx, cy - halfTrack, ex, cy + halfTrack, halfTrack, halfTrack, trackFillPaint)

        // Start thumb
        val sr = thumbRadiusPx * startThumbScale
        canvas.drawCircle(sx, cy, sr, thumbFillPaint)
        canvas.drawCircle(sx, cy, sr - thumbStrokePx * 0.5f, thumbStrokePaint)

        // End thumb
        val er = thumbRadiusPx * endThumbScale
        canvas.drawCircle(ex, cy, er, thumbFillPaint)
        canvas.drawCircle(ex, cy, er - thumbStrokePx * 0.5f, thumbStrokePaint)
    }

    private fun animateThumbScale(isStart: Boolean, target: Float) {
        scaleAnim?.cancel()
        val from = if (isStart) startThumbScale else endThumbScale
        if (from == target) return
        scaleAnim = ValueAnimator.ofFloat(from, target).apply {
            duration = 95L
            interpolator = easeOut
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                if (isStart) startThumbScale = v else endThumbScale = v
                invalidate()
            }
            start()
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val sx = secToX(startSec)
                val ex = secToX(endSec)
                val dStart = abs(event.x - sx)
                val dEnd = abs(event.x - ex)
                activeThumb = when {
                    dStart <= dEnd && dStart <= touchSlopRadiusPx * 2f -> THUMB_START
                    dEnd <= touchSlopRadiusPx * 2f -> THUMB_END
                    dStart <= dEnd -> THUMB_START
                    else -> THUMB_END
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                animateThumbScale(activeThumb == THUMB_START, 1.18f)
                updateFromTouch(event.x)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activeThumb != THUMB_NONE) {
                    updateFromTouch(event.x)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeThumb != THUMB_NONE) {
                    animateThumbScale(activeThumb == THUMB_START, 1f)
                    activeThumb = THUMB_NONE
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float) {
        val sec = xToSec(x)
        var changed = false
        if (activeThumb == THUMB_START) {
            val clamped = sec.coerceIn(0L, max(0L, endSec - 1L))
            if (clamped != startSec) {
                startSec = clamped
                changed = true
            }
        } else if (activeThumb == THUMB_END) {
            val clamped = sec.coerceIn(min(maxSec, startSec + 1L), maxSec)
            if (clamped != endSec) {
                endSec = clamped
                changed = true
            }
        }
        if (changed) {
            invalidate()
            onRangeChanged?.invoke(startSec, endSec, true)
        }
    }

    companion object {
        private const val THUMB_NONE = 0
        private const val THUMB_START = 1
        private const val THUMB_END = 2
    }
}
