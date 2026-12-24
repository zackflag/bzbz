package blbl.cat3399.feature.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.widget.ProgressBar
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import blbl.cat3399.R
import kotlin.math.max
import kotlin.math.roundToInt

class SegmentedSeekBar : AppCompatSeekBar {
    private val skipSegmentPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ContextCompat.getColor(context, R.color.blbl_blue)
            alpha = 170
        }

    private val poiSegmentPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ContextCompat.getColor(context, R.color.blbl_red)
            alpha = 220
        }

    private val poiMarkerHalfWidthPx = (context.resources.displayMetrics.density * 1.5f).coerceAtLeast(1f)
    private val chapterTickHalfWidthPx = (context.resources.displayMetrics.density * 0.9f).coerceAtLeast(1f)
    private val highEnergyMaxHeightPx = context.resources.displayMetrics.density * 18f

    private val chapterTickPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xE6FFFFFF.toInt()
        }

    private val highEnergyFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x44FFFFFF
        }

    private val highEnergyStrokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (context.resources.displayMetrics.density * 1.1f).coerceAtLeast(1f)
            color = 0x99FFFFFF.toInt()
        }

    private var segments: List<SegmentMark> = emptyList()
    private var chapterFractions: List<Float> = emptyList()
    private var highEnergyCurve: FloatArray? = null

    private val tmpRect = RectF()
    private val highEnergyFillPath = Path()
    private val highEnergyStrokePath = Path()

    private var trackHeightPx: Int = 0

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(context, attrs, defStyleAttr)

    fun setTrackHeightPx(heightPx: Int) {
        val v = heightPx.coerceAtLeast(0)
        if (trackHeightPx == v) return
        trackHeightPx = v
        updateTrackBounds()
        invalidate()
    }

    fun setSegments(segments: List<SegmentMark>) {
        this.segments = segments
        invalidate()
    }

    fun clearSegments() {
        setSegments(emptyList())
    }

    fun setChapterFractions(fractions: List<Float>) {
        chapterFractions = fractions
        invalidate()
    }

    fun clearChapters() {
        if (chapterFractions.isEmpty()) return
        chapterFractions = emptyList()
        invalidate()
    }

    fun setHighEnergyCurve(curve: FloatArray?) {
        highEnergyCurve = curve
        invalidate()
    }

    fun clearHighEnergyCurve() {
        if (highEnergyCurve == null) return
        highEnergyCurve = null
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTrackBounds()
    }

    override fun setProgressDrawable(d: android.graphics.drawable.Drawable?) {
        super.setProgressDrawable(d)
        updateTrackBounds()
    }

    private fun updateTrackBounds() {
        val d = progressDrawable ?: return
        if (width <= 0 || height <= 0) return

        val b = d.bounds
        val hasValidBounds = b.width() > 1 && b.height() > 1

        val left =
            if (hasValidBounds) b.left
            else max(paddingLeft, thumbOffset).coerceAtLeast(0)
        val right =
            if (hasValidBounds) b.right
            else (width - max(paddingRight, thumbOffset)).coerceAtLeast(left + 1)

        val contentTop = paddingTop
        val contentBottom = (height - paddingBottom).coerceAtLeast(contentTop + 1)
        val contentHeight = (contentBottom - contentTop).coerceAtLeast(1)

        val desired = trackHeightPx.takeIf { it > 0 } ?: b.height().takeIf { it > 0 } ?: contentHeight
        val h = desired.coerceIn(1, contentHeight)

        val centerY =
            if (hasValidBounds) b.centerY()
            else (contentTop + contentHeight / 2)
        val top = (centerY - h / 2).coerceIn(contentTop, contentBottom - 1)
        val bottom = (top + h).coerceAtMost(contentBottom)

        if (b.left != left || b.top != top || b.right != right || b.bottom != bottom) {
            d.setBounds(left, top, right, bottom)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val curve = highEnergyCurve
        val bounds = progressDrawable?.bounds
        val leftBase = max(paddingLeft, thumbOffset).toFloat()
        val rightBase = (width.toFloat() - max(paddingRight, thumbOffset).toFloat())
        val range = rightBase - leftBase

        if (curve != null && bounds != null && range > 1f) {
            drawHighEnergyCurve(
                canvas = canvas,
                curve = curve,
                baselineY = bounds.top.toFloat(),
                topLimitY = paddingTop.toFloat(),
                leftBase = leftBase,
                rightBase = rightBase,
                range = range,
                maxHeightPx = highEnergyMaxHeightPx,
                fillPath = highEnergyFillPath,
                strokePath = highEnergyStrokePath,
                fillPaint = highEnergyFillPaint,
                strokePaint = highEnergyStrokePaint,
                isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL,
            )
        }

        super.onDraw(canvas)
        if (bounds == null || range <= 1f) return
        val top = bounds.top.toFloat()
        val bottom = bounds.bottom.toFloat()

        if (segments.isNotEmpty()) {
            drawSegments(canvas = canvas, top = top, bottom = bottom, leftBase = leftBase, rightBase = rightBase, range = range, poiOnly = false)
            drawSegments(canvas = canvas, top = top, bottom = bottom, leftBase = leftBase, rightBase = rightBase, range = range, poiOnly = true)
        }
        if (chapterFractions.isNotEmpty()) {
            drawChapterTicks(
                canvas = canvas,
                fractions = chapterFractions,
                top = top,
                bottom = bottom,
                leftBase = leftBase,
                rightBase = rightBase,
                range = range,
                halfWidthPx = chapterTickHalfWidthPx,
                tmpRect = tmpRect,
                paint = chapterTickPaint,
                isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL,
            )
        }
    }

    private fun drawSegments(
        canvas: Canvas,
        top: Float,
        bottom: Float,
        leftBase: Float,
        rightBase: Float,
        range: Float,
        poiOnly: Boolean,
    ) {
        for (seg in segments) {
            val isPoi = seg.style == SegmentMarkStyle.POI
            if (isPoi != poiOnly) continue

            if (isPoi) {
                val centerFraction = seg.startFraction.coerceIn(0f, 1f)
                val center =
                    if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                        rightBase - range * centerFraction
                    } else {
                        leftBase + range * centerFraction
                    }
                val l = (center - poiMarkerHalfWidthPx).coerceIn(leftBase, rightBase)
                val r = (center + poiMarkerHalfWidthPx).coerceIn(l + 1f, rightBase)
                tmpRect.set(l, top, r, bottom)
                canvas.drawRect(tmpRect, poiSegmentPaint)
                continue
            }

            val start = seg.startFraction.coerceIn(0f, 1f)
            val end = seg.endFraction.coerceIn(0f, 1f)
            if (end <= start) continue
            val (l, r) =
                if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                    (rightBase - range * end) to (rightBase - range * start)
                } else {
                    (leftBase + range * start) to (leftBase + range * end)
                }
            tmpRect.set(l, top, r, bottom)
            canvas.drawRect(tmpRect, skipSegmentPaint)
        }
    }
}

class SegmentedProgressBar : ProgressBar {
    private val skipSegmentPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ContextCompat.getColor(context, R.color.blbl_blue)
            alpha = 170
        }

    private val poiSegmentPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ContextCompat.getColor(context, R.color.blbl_red)
            alpha = 220
        }

    private val poiMarkerHalfWidthPx = (context.resources.displayMetrics.density * 1.5f).coerceAtLeast(1f)
    private val chapterTickHalfWidthPx = (context.resources.displayMetrics.density * 0.9f).coerceAtLeast(1f)
    private val highEnergyMaxHeightPx = context.resources.displayMetrics.density * 18f

    private val chapterTickPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xE6FFFFFF.toInt()
        }

    private val highEnergyFillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x44FFFFFF
        }

    private val highEnergyStrokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (context.resources.displayMetrics.density * 1.1f).coerceAtLeast(1f)
            color = 0x99FFFFFF.toInt()
        }

    private var segments: List<SegmentMark> = emptyList()
    private var chapterFractions: List<Float> = emptyList()
    private var highEnergyCurve: FloatArray? = null

    private val tmpRect = RectF()
    private val highEnergyFillPath = Path()
    private val highEnergyStrokePath = Path()

    private var trackHeightPx: Int = 0
    private var trackVerticalOffsetPx: Int = 0

    private var thumbDrawable: Drawable? = null
    private var thumbOffsetPx: Int = 0

    constructor(context: Context) : super(context)

    constructor(context: Context, attrs: AttributeSet?) : super(context, attrs)

    constructor(context: Context, attrs: AttributeSet?, defStyleAttr: Int) : super(context, attrs, defStyleAttr)

    fun setTrackHeightPx(heightPx: Int) {
        val v = heightPx.coerceAtLeast(0)
        if (trackHeightPx == v) return
        trackHeightPx = v
        updateTrackBounds()
        invalidate()
    }

    fun setTrackVerticalOffsetPx(offsetPx: Int) {
        if (trackVerticalOffsetPx == offsetPx) return
        trackVerticalOffsetPx = offsetPx
        updateTrackBounds()
        invalidate()
    }

    fun setThumbDrawable(drawable: Drawable?) {
        thumbDrawable?.callback = null
        thumbDrawable =
            drawable?.mutate()?.apply {
                callback = this@SegmentedProgressBar
                state = drawableState
                DrawableCompat.setLayoutDirection(this, this@SegmentedProgressBar.layoutDirection)
            }
        thumbOffsetPx =
            (
                thumbDrawable?.intrinsicWidth?.takeIf { it > 0 }
                    ?: thumbDrawable?.minimumWidth?.takeIf { it > 0 }
                    ?: 0
            ) / 2
        updateTrackBounds()
        invalidate()
    }

    fun setSegments(segments: List<SegmentMark>) {
        this.segments = segments
        invalidate()
    }

    fun clearSegments() {
        setSegments(emptyList())
    }

    fun setChapterFractions(fractions: List<Float>) {
        chapterFractions = fractions
        invalidate()
    }

    fun clearChapters() {
        if (chapterFractions.isEmpty()) return
        chapterFractions = emptyList()
        invalidate()
    }

    fun setHighEnergyCurve(curve: FloatArray?) {
        highEnergyCurve = curve
        invalidate()
    }

    fun clearHighEnergyCurve() {
        if (highEnergyCurve == null) return
        highEnergyCurve = null
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateTrackBounds()
    }

    override fun setProgressDrawable(d: Drawable?) {
        super.setProgressDrawable(d)
        updateTrackBounds()
    }

    override fun verifyDrawable(who: Drawable): Boolean = who === thumbDrawable || super.verifyDrawable(who)

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        thumbDrawable?.state = drawableState
    }

    override fun jumpDrawablesToCurrentState() {
        super.jumpDrawablesToCurrentState()
        thumbDrawable?.jumpToCurrentState()
    }

    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        thumbDrawable?.let { DrawableCompat.setLayoutDirection(it, layoutDirection) }
    }

    private fun updateTrackBounds() {
        val d = progressDrawable ?: return
        if (width <= 0 || height <= 0) return

        val left = max(paddingLeft, thumbOffsetPx).coerceAtLeast(0)
        val right = (width - max(paddingRight, thumbOffsetPx)).coerceAtLeast(left + 1)

        val contentTop = paddingTop
        val contentBottom = (height - paddingBottom).coerceAtLeast(contentTop + 1)
        val contentHeight = (contentBottom - contentTop).coerceAtLeast(1)

        val desired =
            trackHeightPx.takeIf { it > 0 }
                ?: d.intrinsicHeight.takeIf { it > 0 }
                ?: d.bounds.height().takeIf { it > 0 }
                ?: contentHeight
        val h = desired.coerceIn(1, contentHeight)
        val centeredTop = contentTop + ((contentHeight - h) / 2)
        val top = (centeredTop + trackVerticalOffsetPx).coerceIn(contentTop, contentBottom - h)
        val bottom = (top + h).coerceAtMost(contentBottom)

        if (d.bounds.left != left || d.bounds.top != top || d.bounds.right != right || d.bounds.bottom != bottom) {
            d.setBounds(left, top, right, bottom)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val curve = highEnergyCurve
        val bounds = progressDrawable?.bounds
        if (curve != null && bounds != null) {
            val leftBase = bounds.left.toFloat()
            val rightBase = bounds.right.toFloat()
            val range = rightBase - leftBase
            if (range > 1f) {
                drawHighEnergyCurve(
                    canvas = canvas,
                    curve = curve,
                    baselineY = bounds.top.toFloat(),
                    topLimitY = paddingTop.toFloat(),
                    leftBase = leftBase,
                    rightBase = rightBase,
                    range = range,
                    maxHeightPx = highEnergyMaxHeightPx,
                    fillPath = highEnergyFillPath,
                    strokePath = highEnergyStrokePath,
                    fillPaint = highEnergyFillPaint,
                    strokePaint = highEnergyStrokePaint,
                    isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL,
                )
            }
        }

        super.onDraw(canvas)

        if (bounds == null) return
        val top = bounds.top.toFloat()
        val bottom = bounds.bottom.toFloat()

        val leftBase = bounds.left.toFloat()
        val rightBase = bounds.right.toFloat()
        val range = rightBase - leftBase
        if (range > 1f && segments.isNotEmpty()) {
            drawSegments(canvas = canvas, top = top, bottom = bottom, leftBase = leftBase, rightBase = rightBase, range = range, poiOnly = false)
            drawSegments(canvas = canvas, top = top, bottom = bottom, leftBase = leftBase, rightBase = rightBase, range = range, poiOnly = true)
        }
        if (range > 1f && chapterFractions.isNotEmpty()) {
            drawChapterTicks(
                canvas = canvas,
                fractions = chapterFractions,
                top = top,
                bottom = bottom,
                leftBase = leftBase,
                rightBase = rightBase,
                range = range,
                halfWidthPx = chapterTickHalfWidthPx,
                tmpRect = tmpRect,
                paint = chapterTickPaint,
                isRtl = layoutDirection == View.LAYOUT_DIRECTION_RTL,
            )
        }
        drawThumb(canvas)
    }

    private fun drawSegments(
        canvas: Canvas,
        top: Float,
        bottom: Float,
        leftBase: Float,
        rightBase: Float,
        range: Float,
        poiOnly: Boolean,
    ) {
        for (seg in segments) {
            val isPoi = seg.style == SegmentMarkStyle.POI
            if (isPoi != poiOnly) continue

            if (isPoi) {
                val centerFraction = seg.startFraction.coerceIn(0f, 1f)
                val center =
                    if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                        rightBase - range * centerFraction
                    } else {
                        leftBase + range * centerFraction
                    }
                val l = (center - poiMarkerHalfWidthPx).coerceIn(leftBase, rightBase)
                val r = (center + poiMarkerHalfWidthPx).coerceIn(l + 1f, rightBase)
                tmpRect.set(l, top, r, bottom)
                canvas.drawRect(tmpRect, poiSegmentPaint)
                continue
            }

            val start = seg.startFraction.coerceIn(0f, 1f)
            val end = seg.endFraction.coerceIn(0f, 1f)
            if (end <= start) continue
            val (l, r) =
                if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                    (rightBase - range * end) to (rightBase - range * start)
                } else {
                    (leftBase + range * start) to (leftBase + range * end)
                }
            tmpRect.set(l, top, r, bottom)
            canvas.drawRect(tmpRect, skipSegmentPaint)
        }
    }

    private fun drawThumb(canvas: Canvas) {
        val thumb = thumbDrawable ?: return
        if (!isEnabled || max <= 0) return

        val bounds = progressDrawable?.bounds ?: return
        val leftBase = bounds.left.toFloat()
        val rightBase = bounds.right.toFloat()
        val range = rightBase - leftBase
        if (range <= 1f) return

        val progressFraction = (progress.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        val center =
            if (layoutDirection == View.LAYOUT_DIRECTION_RTL) {
                rightBase - (range * progressFraction)
            } else {
                leftBase + (range * progressFraction)
            }

        val drawableWidth =
            thumb.intrinsicWidth.takeIf { it > 0 }
                ?: thumb.minimumWidth.takeIf { it > 0 }
                ?: (height - paddingTop - paddingBottom).coerceAtLeast(1)
        val drawableHeight =
            thumb.intrinsicHeight.takeIf { it > 0 }
                ?: thumb.minimumHeight.takeIf { it > 0 }
                ?: (height - paddingTop - paddingBottom).coerceAtLeast(1)

        val minLeft = paddingLeft
        val maxLeft = (width - paddingRight - drawableWidth).coerceAtLeast(minLeft)
        val left = (center - (drawableWidth / 2f)).roundToInt().coerceIn(minLeft, maxLeft)
        val top = ((height - drawableHeight) / 2f).roundToInt()

        thumb.setBounds(left, top, left + drawableWidth, top + drawableHeight)
        thumb.draw(canvas)
    }
}

private fun drawChapterTicks(
    canvas: Canvas,
    fractions: List<Float>,
    top: Float,
    bottom: Float,
    leftBase: Float,
    rightBase: Float,
    range: Float,
    halfWidthPx: Float,
    tmpRect: RectF,
    paint: Paint,
    isRtl: Boolean,
) {
    for (raw in fractions) {
        val f = raw.coerceIn(0f, 1f)
        if (f <= 0.002f || f >= 0.998f) continue
        val center = if (isRtl) rightBase - range * f else leftBase + range * f
        val l = (center - halfWidthPx).coerceIn(leftBase, rightBase)
        val r = (center + halfWidthPx).coerceIn(l + 1f, rightBase)
        tmpRect.set(l, top, r, bottom)
        canvas.drawRect(tmpRect, paint)
    }
}

private fun drawHighEnergyCurve(
    canvas: Canvas,
    curve: FloatArray,
    baselineY: Float,
    topLimitY: Float,
    leftBase: Float,
    rightBase: Float,
    range: Float,
    maxHeightPx: Float,
    fillPath: Path,
    strokePath: Path,
    fillPaint: Paint,
    strokePaint: Paint,
    isRtl: Boolean,
) {
    if (curve.size < 2) return
    val availableAbove = (baselineY - topLimitY).coerceAtLeast(0f)
    val curveHeight = availableAbove.coerceAtMost(maxHeightPx)
    if (curveHeight < 3f) return

    fillPath.reset()
    strokePath.reset()
    val count = curve.size
    val denom = (count - 1).toFloat()

    for (i in 0 until count) {
        val frac = i.toFloat() / denom
        val x = if (isRtl) rightBase - range * frac else leftBase + range * frac
        val y = baselineY - curve[i].coerceIn(0f, 1f) * curveHeight
        if (i == 0) {
            fillPath.moveTo(x, baselineY)
            fillPath.lineTo(x, y)
            strokePath.moveTo(x, y)
        } else {
            val prevFrac = (i - 1).toFloat() / denom
            val prevX = if (isRtl) rightBase - range * prevFrac else leftBase + range * prevFrac
            val prevY = baselineY - curve[i - 1].coerceIn(0f, 1f) * curveHeight
            val midX = (prevX + x) * 0.5f
            val midY = (prevY + y) * 0.5f
            fillPath.quadTo(prevX, prevY, midX, midY)
            strokePath.quadTo(prevX, prevY, midX, midY)
            if (i == count - 1) {
                fillPath.lineTo(x, y)
                strokePath.lineTo(x, y)
            }
        }
    }
    val endX = if (isRtl) leftBase else rightBase
    fillPath.lineTo(endX, baselineY)
    fillPath.close()

    canvas.drawPath(fillPath, fillPaint)
    canvas.drawPath(strokePath, strokePaint)
}
