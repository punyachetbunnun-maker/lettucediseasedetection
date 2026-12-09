package com.lettuceguard.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class FieldMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var plants: List<MappedPlant> = emptyList()
    private var userLocation: GeoPoint? = null
    var onPlantSelected: ((MappedPlant) -> Unit)? = null

    // Reference Geographic Origin (0m, 0m in local metric space)
    private var refLat: Double = 13.756300
    private var refLng: Double = 100.501800
    private var hasCustomRef: Boolean = false

    // Transform State (Pan & Zoom)
    private var scaleFactor = 1.0f
    private var panOffset = PointF(0f, 0f)

    private var selectedPlant: MappedPlant? = null

    companion object {
        const val METERS_PER_DEG_LAT = 111320.0
        const val GRID_CELL_SIZE_METERS = 3.0f // Exact 3x3 meters grid cell
        const val BASE_PIXELS_PER_METER = 28.0f // 1 meter = 28px at 1.0x (3m = 84px)
    }

    // Paints
    private val bgPaint = Paint().apply {
        color = Color.parseColor("#121814")
        style = Paint.Style.FILL
    }

    // 3x3 meter grid lines: anchored to world space
    private val gridPaint = Paint().apply {
        color = Color.parseColor("#1E2D23")
        strokeWidth = 2f
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(8f, 8f), 0f)
        isAntiAlias = true
    }

    // Major grid lines every 15 meters (5 cells)
    private val majorGridPaint = Paint().apply {
        color = Color.parseColor("#2B3F32")
        strokeWidth = 2.5f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    // Center origin axes (0m East / 0m North)
    private val originAxisPaint = Paint().apply {
        color = Color.parseColor("#385241")
        strokeWidth = 3f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    private val plantPaint = Paint().apply {
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val plantRingPaint = Paint().apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    private val userDotPaint = Paint().apply {
        color = Color.parseColor("#29B6F6")
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val userRadiusPaint = Paint().apply {
        color = Color.parseColor("#3329B6F6")
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val textPaint = Paint().apply {
        color = Color.parseColor("#F1F5F2")
        textSize = 28f
        typeface = Typeface.DEFAULT_BOLD
        isAntiAlias = true
    }

    private val gridLabelPaint = Paint().apply {
        color = Color.parseColor("#5A7363")
        textSize = 18f
        typeface = Typeface.MONOSPACE
        isAntiAlias = true
    }

    private val scaleBarPaint = Paint().apply {
        color = Color.parseColor("#00E676")
        strokeWidth = 5f
        style = Paint.Style.STROKE
        isAntiAlias = true
    }

    // Touch & Scale Gesture Detectors with smooth focal-point zoom
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val prevScale = scaleFactor
            scaleFactor *= detector.scaleFactor
            scaleFactor = max(0.25f, min(scaleFactor, 8.0f))

            // Keep zoom centered on the user's two-finger focal point
            val factor = scaleFactor / prevScale
            val focusX = detector.focusX
            val focusY = detector.focusY
            panOffset.x = focusX - (focusX - panOffset.x - width / 2f) * factor - width / 2f
            panOffset.y = focusY - (focusY - panOffset.y - height / 2f) * factor - height / 2f

            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            panOffset.x -= distanceX
            panOffset.y -= distanceY
            invalidate()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            handleTap(e.x, e.y)
            return true
        }
    })

    fun setFieldData(plantList: List<MappedPlant>, userLoc: GeoPoint?) {
        this.plants = plantList
        this.userLocation = userLoc
        updateReferenceOrigin()
        invalidate()
    }

    fun updateUserLocation(userLoc: GeoPoint) {
        this.userLocation = userLoc
        if (!hasCustomRef) {
            updateReferenceOrigin()
        }
        invalidate()
    }

    fun resetView() {
        scaleFactor = 1.0f
        panOffset.set(0f, 0f)
        updateReferenceOrigin()
        invalidate()
    }

    fun centerOnPlant(plant: MappedPlant) {
        selectedPlant = plant
        val wm = geoToWorldMeters(plant.latitude, plant.longitude)
        val ppm = BASE_PIXELS_PER_METER * scaleFactor
        panOffset.set(-wm.x * ppm, wm.y * ppm)
        invalidate()
    }

    fun clearSelection() {
        selectedPlant = null
        invalidate()
    }

    private fun updateReferenceOrigin() {
        if (plants.isNotEmpty()) {
            refLat = plants.map { it.latitude }.average()
            refLng = plants.map { it.longitude }.average()
            hasCustomRef = true
        } else if (userLocation != null) {
            refLat = userLocation!!.latitude
            refLng = userLocation!!.longitude
            hasCustomRef = true
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        var handled = scaleDetector.onTouchEvent(event)
        handled = gestureDetector.onTouchEvent(event) || handled
        return handled || super.onTouchEvent(event)
    }

    private fun handleTap(touchX: Float, touchY: Float) {
        val tapRadius = 55f
        var closestPlant: MappedPlant? = null
        var closestDist = Float.MAX_VALUE

        for (plant in plants) {
            val pt = geoToScreen(plant.latitude, plant.longitude)
            val dx = pt.x - touchX
            val dy = pt.y - touchY
            val dist = sqrt(dx * dx + dy * dy)
            if (dist < tapRadius && dist < closestDist) {
                closestDist = dist
                closestPlant = plant
            }
        }

        selectedPlant = closestPlant
        invalidate()
        closestPlant?.let { onPlantSelected?.invoke(it) }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Draw Field Background
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // 2. Draw 3x3 Meter Geographic Grid Lines (Fixed in world-space coordinates)
        draw3x3MeterGrid(canvas, w, h)

        // 3. Draw Compass North Arrow
        drawCompass(canvas, w - 70f, 70f)

        // 4. Empty State message if field has no records
        if (plants.isEmpty() && userLocation == null) {
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 34f
            canvas.drawText("Empty Field Grid (3m × 3m cells)", w / 2f, h / 2f - 20f, textPaint)
            textPaint.textSize = 24f
            textPaint.color = Color.parseColor("#A0ABA2")
            canvas.drawText("Scan lettuce leaves to automatically log plants here.", w / 2f, h / 2f + 25f, textPaint)
            textPaint.color = Color.parseColor("#F1F5F2")
            drawScaleBar(canvas, 30f, h - 30f)
            return
        }

        // 5. Draw Mapped Plants (Anchored to geographic coordinates)
        for ((index, plant) in plants.withIndex()) {
            val pt = geoToScreen(plant.latitude, plant.longitude)

            // Skip rendering if off-screen by large margin
            if (pt.x < -60f || pt.x > w + 60f || pt.y < -60f || pt.y > h + 60f) continue

            val markerRadius = 18f * max(0.7f, min(scaleFactor, 2.0f))

            // Selection halo
            if (plant == selectedPlant) {
                plantPaint.color = Color.WHITE
                canvas.drawCircle(pt.x, pt.y, markerRadius + 8f, plantPaint)
            }

            // Outer ring
            plantRingPaint.color = Color.WHITE
            canvas.drawCircle(pt.x, pt.y, markerRadius, plantRingPaint)

            // Inner colored circle
            plantPaint.color = plant.color
            canvas.drawCircle(pt.x, pt.y, markerRadius - 2f, plantPaint)

            // Plant ID number inside
            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = markerRadius * 0.9f
            textPaint.color = Color.WHITE
            canvas.drawText("${index + 1}", pt.x, pt.y + markerRadius * 0.35f, textPaint)

            // Disease label above marker
            textPaint.textSize = 17f
            textPaint.color = plant.color
            canvas.drawText(plant.displayLabel, pt.x, pt.y - markerRadius - 8f, textPaint)
        }

        // 6. Draw User Location Dot
        userLocation?.let { u ->
            val uPt = geoToScreen(u.latitude, u.longitude)
            val ppm = BASE_PIXELS_PER_METER * scaleFactor
            val radPx = max(16f, (u.accuracy) * ppm)
            canvas.drawCircle(uPt.x, uPt.y, radPx, userRadiusPaint)
            canvas.drawCircle(uPt.x, uPt.y, 14f * max(0.8f, min(scaleFactor, 1.8f)), userDotPaint)

            textPaint.textAlign = Paint.Align.CENTER
            textPaint.textSize = 18f
            textPaint.color = Color.parseColor("#29B6F6")
            canvas.drawText("You", uPt.x, uPt.y - 20f, textPaint)
        }

        // 7. Draw Scale Bar (Indicating 3 Meters = 1 Grid Cell)
        drawScaleBar(canvas, 30f, h - 30f)
    }

    /**
     * Draws grid lines where each cell is guaranteed to be exactly 3.0 x 3.0 meters in the real world.
     * When zoomed in or out, each line remains firmly anchored to its geographic coordinate.
     */
    private fun draw3x3MeterGrid(canvas: Canvas, w: Float, h: Float) {
        val topLeftMeters = screenToWorldMeters(0f, 0f)
        val bottomRightMeters = screenToWorldMeters(w, h)

        val minXMeters = min(topLeftMeters.x, bottomRightMeters.x)
        val maxXMeters = max(topLeftMeters.x, bottomRightMeters.x)
        val minYMeters = min(topLeftMeters.y, bottomRightMeters.y)
        val maxYMeters = max(topLeftMeters.y, bottomRightMeters.y)

        // Vertical lines (East-West progression) every 3 meters
        val firstGridX = (kotlin.math.floor(minXMeters / GRID_CELL_SIZE_METERS) * GRID_CELL_SIZE_METERS).toFloat()
        var curX = firstGridX
        while (curX <= maxXMeters + GRID_CELL_SIZE_METERS) {
            val screenPt = worldMetersToScreen(curX, 0f)
            val isOrigin = kotlin.math.abs(curX) < 0.1f
            val isMajor = kotlin.math.abs(curX % 15.0f) < 0.1f

            val paint = if (isOrigin) originAxisPaint else if (isMajor) majorGridPaint else gridPaint
            canvas.drawLine(screenPt.x, 0f, screenPt.x, h, paint)

            // Cell distance label if zoomed in sufficiently
            if (scaleFactor >= 0.8f && (isMajor || scaleFactor >= 1.8f)) {
                gridLabelPaint.textAlign = Paint.Align.LEFT
                canvas.drawText("${curX.toInt()}m", screenPt.x + 4f, h - 10f, gridLabelPaint)
            }

            curX += GRID_CELL_SIZE_METERS
        }

        // Horizontal lines (North-South progression) every 3 meters
        val firstGridY = (kotlin.math.floor(minYMeters / GRID_CELL_SIZE_METERS) * GRID_CELL_SIZE_METERS).toFloat()
        var curY = firstGridY
        while (curY <= maxYMeters + GRID_CELL_SIZE_METERS) {
            val screenPt = worldMetersToScreen(0f, curY)
            val isOrigin = kotlin.math.abs(curY) < 0.1f
            val isMajor = kotlin.math.abs(curY % 15.0f) < 0.1f

            val paint = if (isOrigin) originAxisPaint else if (isMajor) majorGridPaint else gridPaint
            canvas.drawLine(0f, screenPt.y, w, screenPt.y, paint)

            if (scaleFactor >= 0.8f && (isMajor || scaleFactor >= 1.8f)) {
                gridLabelPaint.textAlign = Paint.Align.LEFT
                canvas.drawText("${curY.toInt()}m", 8f, screenPt.y - 4f, gridLabelPaint)
            }

            curY += GRID_CELL_SIZE_METERS
        }
    }

    private fun geoToWorldMeters(lat: Double, lng: Double): PointF {
        val radLat = Math.toRadians(refLat)
        val metersPerDegLng = METERS_PER_DEG_LAT * cos(radLat)
        val xMeters = ((lng - refLng) * metersPerDegLng).toFloat()
        val yMeters = ((lat - refLat) * METERS_PER_DEG_LAT).toFloat() // North is +Y
        return PointF(xMeters, yMeters)
    }

    private fun worldMetersToScreen(xMeters: Float, yMeters: Float): PointF {
        val ppm = BASE_PIXELS_PER_METER * scaleFactor
        val cx = width / 2f + panOffset.x
        val cy = height / 2f + panOffset.y
        val sx = cx + xMeters * ppm
        val sy = cy - yMeters * ppm // Screen Y increases downwards; North (+Y) moves up
        return PointF(sx, sy)
    }

    private fun screenToWorldMeters(sx: Float, sy: Float): PointF {
        val ppm = BASE_PIXELS_PER_METER * scaleFactor
        val cx = width / 2f + panOffset.x
        val cy = height / 2f + panOffset.y
        val xMeters = (sx - cx) / ppm
        val yMeters = -(sy - cy) / ppm
        return PointF(xMeters, yMeters)
    }

    private fun geoToScreen(lat: Double, lng: Double): PointF {
        val wm = geoToWorldMeters(lat, lng)
        return worldMetersToScreen(wm.x, wm.y)
    }

    private fun drawCompass(canvas: Canvas, cx: Float, cy: Float) {
        val compassPaint = Paint().apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.FILL
            isAntiAlias = true
        }
        val p = android.graphics.Path()
        p.moveTo(cx, cy - 25f) // North tip
        p.lineTo(cx - 10f, cy + 15f)
        p.lineTo(cx, cy + 8f)
        p.close()
        canvas.drawPath(p, compassPaint)

        compassPaint.color = Color.parseColor("#757575")
        val p2 = android.graphics.Path()
        p2.moveTo(cx, cy - 25f)
        p2.lineTo(cx + 10f, cy + 15f)
        p2.lineTo(cx, cy + 8f)
        p2.close()
        canvas.drawPath(p2, compassPaint)

        textPaint.textSize = 20f
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Color.parseColor("#00E676")
        canvas.drawText("N", cx, cy - 30f, textPaint)
    }

    private fun drawScaleBar(canvas: Canvas, x: Float, y: Float) {
        val ppm = BASE_PIXELS_PER_METER * scaleFactor
        // Exactly 3 meters (1 grid cell size)
        val cellWidthPx = GRID_CELL_SIZE_METERS * ppm

        canvas.drawLine(x, y, x + cellWidthPx, y, scaleBarPaint)
        canvas.drawLine(x, y - 8f, x, y + 8f, scaleBarPaint)
        canvas.drawLine(x + cellWidthPx, y - 8f, x + cellWidthPx, y + 8f, scaleBarPaint)

        textPaint.textAlign = Paint.Align.LEFT
        textPaint.textSize = 18f
        textPaint.color = Color.parseColor("#00E676")
        canvas.drawText("3m (1 Grid Cell)", x + 6f, y - 12f, textPaint)
    }
}
