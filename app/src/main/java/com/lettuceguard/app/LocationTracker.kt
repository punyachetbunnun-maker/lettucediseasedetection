package com.lettuceguard.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.max
import kotlin.math.min

data class GeoPoint(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val timestamp: Long,
    val satellitesUsed: Int = 0,
    val isCalibrated: Boolean = false
)

class LocationTracker(private val context: Context) {

    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastKnownGeoPoint: GeoPoint? = null
    private var isTracking = false
    private var listener: ((GeoPoint) -> Unit)? = null

    // Satellite monitoring
    private var satellitesInView = 0
    private var satellitesUsedInFix = 0

    // Rolling window for continuous weighted average filtering
    private val windowFixes = ArrayList<GeoPoint>()
    private val maxWindowSize = 5

    // Recalibration state
    var isCalibrating: Boolean = false
        private set
    private var recalibrationCallback: ((GeoPoint) -> Unit)? = null
    private var recalibrationTimeoutRunnable: Runnable? = null

    private val gnssStatusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            val total = status.satelliteCount
            var used = 0
            for (i in 0 until total) {
                if (status.usedInFix(i)) {
                    used++
                }
            }
            satellitesInView = total
            satellitesUsedInFix = used
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            processRawLocation(location)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun processRawLocation(location: Location) {
        val rawPoint = GeoPoint(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracy = location.accuracy,
            timestamp = location.time,
            satellitesUsed = satellitesUsedInFix,
            isCalibrated = false
        )

        // Check if recalibration burst is active
        if (isCalibrating && recalibrationCallback != null) {
            recalibrationCallback?.invoke(rawPoint)
            return
        }

        // Rolling Window Filter:
        // 1. Detect large jumps (user moved > 10m away from current cluster):
        if (windowFixes.isNotEmpty()) {
            val currentAvg = windowFixes.last()
            val dist = distanceMeters(currentAvg, rawPoint)
            if (dist > 10.0f) {
                // User moved to a new physical location; flush old stationary history
                windowFixes.clear()
            }
        }

        // 2. Add raw point to buffer
        windowFixes.add(rawPoint)
        if (windowFixes.size > maxWindowSize) {
            windowFixes.removeAt(0)
        }

        // 3. Compute accuracy-weighted moving centroid
        var totalWeight = 0.0
        var weightedLat = 0.0
        var weightedLng = 0.0

        for (p in windowFixes) {
            // Inverse-variance weight: higher accuracy (lower meters) gets much higher weight
            val sigma = max(1.0f, p.accuracy)
            val w = 1.0 / (sigma * sigma)
            totalWeight += w
            weightedLat += p.latitude * w
            weightedLng += p.longitude * w
        }

        val smoothedLat = if (totalWeight > 0) weightedLat / totalWeight else rawPoint.latitude
        val smoothedLng = if (totalWeight > 0) weightedLng / totalWeight else rawPoint.longitude

        // Refined accuracy estimation: multi-sample averaging reduces standard error
        val bestRawAcc = windowFixes.minOf { it.accuracy }
        val smoothedAcc = max(1.2f, min(rawPoint.accuracy, (bestRawAcc * 0.9f)))

        val smoothedPoint = GeoPoint(
            latitude = smoothedLat,
            longitude = smoothedLng,
            accuracy = smoothedAcc,
            timestamp = rawPoint.timestamp,
            satellitesUsed = satellitesUsedInFix,
            isCalibrated = false
        )

        lastKnownGeoPoint = smoothedPoint
        listener?.invoke(smoothedPoint)
    }

    fun hasPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isGpsEnabled(): Boolean {
        return locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true ||
                locationManager?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true
    }

    @SuppressLint("MissingPermission")
    fun startTracking(onUpdate: (GeoPoint) -> Unit) {
        if (!hasPermission()) return
        listener = onUpdate

        val mgr = locationManager ?: return
        if (isTracking) return

        // Register satellite status callback
        try {
            mgr.registerGnssStatusCallback(gnssStatusCallback, mainHandler)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // 1. Check last known location immediately
        val lastGps = mgr.getLastKnownLocation(LocationManager.GPS_PROVIDER)
        val lastNet = mgr.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        val bestLast = when {
            lastGps != null && lastNet != null -> if (lastGps.accuracy <= lastNet.accuracy) lastGps else lastNet
            lastGps != null -> lastGps
            else -> lastNet
        }
        bestLast?.let {
            val p = GeoPoint(it.latitude, it.longitude, it.accuracy, it.time, satellitesUsed = satellitesUsedInFix)
            lastKnownGeoPoint = p
            windowFixes.add(p)
            onUpdate(p)
        }

        // 2. Request high-frequency continuous location updates (1000ms, 0.0m)
        try {
            if (mgr.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                mgr.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    1000L, // Pull coordinate every 1 second
                    0.0f,  // Continuous: pull even when stationary next to a plant
                    locationListener
                )
            }
            if (mgr.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                mgr.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    2000L,
                    0.0f,
                    locationListener
                )
            }
            isTracking = true
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun stopTracking() {
        if (isTracking) {
            try {
                locationManager?.removeUpdates(locationListener)
                locationManager?.unregisterGnssStatusCallback(gnssStatusCallback)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            recalibrationTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            isTracking = false
            isCalibrating = false
            listener = null
        }
    }

    /**
     * Actively recalibrates the GPS by gathering a cluster of fresh GNSS fixes,
     * computing the optimal weighted centroid, and anchoring the position.
     */
    fun recalibrate(
        targetSamples: Int = 4,
        onProgress: (gathered: Int, total: Int, currentAccuracy: Float) -> Unit,
        onComplete: (GeoPoint) -> Unit
    ) {
        if (!hasPermission() || !isGpsEnabled()) {
            lastKnownGeoPoint?.let { onComplete(it) }
            return
        }

        isCalibrating = true
        val calibrationSamples = ArrayList<GeoPoint>()

        // Safety timeout: if GPS doesn't deliver targetSamples within 5 seconds, finalize with whatever is collected
        recalibrationTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        recalibrationTimeoutRunnable = Runnable {
            if (isCalibrating) {
                finishCalibration(calibrationSamples, onComplete)
            }
        }.also { mainHandler.postDelayed(it, 5000L) }

        recalibrationCallback = { sample ->
            calibrationSamples.add(sample)
            onProgress(calibrationSamples.size, targetSamples, sample.accuracy)

            if (calibrationSamples.size >= targetSamples) {
                recalibrationTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                finishCalibration(calibrationSamples, onComplete)
            }
        }
    }

    private fun finishCalibration(samples: List<GeoPoint>, onComplete: (GeoPoint) -> Unit) {
        isCalibrating = false
        recalibrationCallback = null

        val validSamples = samples.ifEmpty {
            lastKnownGeoPoint?.let { listOf(it) } ?: emptyList()
        }

        if (validSamples.isNotEmpty()) {
            var totalWeight = 0.0
            var weightedLat = 0.0
            var weightedLng = 0.0

            for (p in validSamples) {
                val sigma = max(0.8f, p.accuracy)
                val w = 1.0 / (sigma * sigma)
                totalWeight += w
                weightedLat += p.latitude * w
                weightedLng += p.longitude * w
            }

            val finalLat = weightedLat / totalWeight
            val finalLng = weightedLng / totalWeight
            val minAcc = validSamples.minOf { it.accuracy }
            val calibratedAcc = max(1.0f, minAcc * 0.75f)

            val calibratedPoint = GeoPoint(
                latitude = finalLat,
                longitude = finalLng,
                accuracy = calibratedAcc,
                timestamp = System.currentTimeMillis(),
                satellitesUsed = satellitesUsedInFix,
                isCalibrated = true
            )

            lastKnownGeoPoint = calibratedPoint
            windowFixes.clear()
            windowFixes.add(calibratedPoint)

            listener?.invoke(calibratedPoint)
            onComplete(calibratedPoint)
        } else {
            lastKnownGeoPoint?.let { onComplete(it) }
        }
    }

    fun getCurrentPoint(): GeoPoint? = lastKnownGeoPoint

    companion object {
        fun distanceMeters(p1: GeoPoint, p2: GeoPoint): Float {
            val results = FloatArray(1)
            Location.distanceBetween(
                p1.latitude, p1.longitude,
                p2.latitude, p2.longitude,
                results
            )
            return results[0]
        }
    }
}
