package com.lettuceguard.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat

data class DetectionResult(
    val boundingBox: RectF, // Normalized coordinates [0f..1f] (left, top, right, bottom)
    val label: String,
    val confidence: Float,
    val color: Int
)

class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var results: List<DetectionResult> = emptyList()

    private val boxPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        isAntiAlias = true
    }

    private val boxFillPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val textBgPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = ContextCompat.getColor(context, R.color.white)
        textSize = 38f
        typeface = Typeface.DEFAULT_BOLD
        isAntiAlias = true
    }

    fun setResults(detectionResults: List<DetectionResult>) {
        this.results = detectionResults
        invalidate()
    }

    fun clear() {
        this.results = emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()

        for (result in results) {
            val box = result.boundingBox
            // Map normalized coordinates to screen pixel coordinates
            val left = box.left * viewWidth
            val top = box.top * viewHeight
            val right = box.right * viewWidth
            val bottom = box.bottom * viewHeight

            // Set dynamic color based on disease category
            boxPaint.color = result.color
            boxFillPaint.color = (result.color and 0x00FFFFFF) or 0x22000000 // 13% opacity fill
            textBgPaint.color = result.color

            val rectF = RectF(left, top, right, bottom)

            // Draw bounding box
            canvas.drawRoundRect(rectF, 16f, 16f, boxFillPaint)
            canvas.drawRoundRect(rectF, 16f, 16f, boxPaint)

            // Format label text: e.g. "Downy Mildew: 94%"
            val labelText = "${formatLabel(result.label)} ${(result.confidence * 100).toInt()}%"
            val textWidth = textPaint.measureText(labelText)
            val textHeight = 44f
            val padding = 14f

            // Tag background position
            val tagTop = if (top - textHeight - padding * 2 < 0) top else top - textHeight - padding * 2
            val tagRect = RectF(
                left,
                tagTop,
                left + textWidth + (padding * 2),
                tagTop + textHeight + (padding * 2)
            )

            canvas.drawRoundRect(tagRect, 12f, 12f, textBgPaint)
            canvas.drawText(
                labelText,
                left + padding,
                tagTop + textHeight + padding - 6f,
                textPaint
            )
        }
    }

    private fun formatLabel(rawLabel: String): String {
        return when (rawLabel.lowercase().replace("_", " ").trim()) {
            "downy mildew" -> "Downy Mildew"
            "powdery mildew" -> "Powdery Mildew"
            "healthy" -> "Healthy Lettuce"
            else -> rawLabel.replace("_", " ").replaceFirstChar { it.uppercase() }
        }
    }
}
