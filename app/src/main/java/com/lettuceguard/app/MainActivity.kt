package com.lettuceguard.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.lettuceguard.app.databinding.ActivityMainBinding
import com.lettuceguard.app.databinding.DialogPlantDetailBinding
import com.lettuceguard.app.databinding.ItemModelCardBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        /** Consecutive camera frames that must contain lettuce before a result is shown or pinned. */
        private const val REQUIRED_STABLE_FRAMES = 2
    }

    enum class AppWorkspace {
        NORMAL, TEST
    }

    private lateinit var binding: ActivityMainBinding
    private var detector: LettuceDetector? = null
    private var camera: Camera? = null
    private var cameraExecutor: ExecutorService? = null
    private var currentTestBitmap: Bitmap? = null
    private var latestCameraBitmap: Bitmap? = null
    private var isCameraActive = false
    private var isTorchOn: Boolean = false

    private lateinit var locationTracker: LocationTracker
    private lateinit var plantRepository: PlantFieldRepository
    private lateinit var modelManager: ModelManager
    private lateinit var pinnedPlantAdapter: PinnedPlantAdapter

    private var currentWorkspace = AppWorkspace.NORMAL
    private var isUpdatingTabsInternally = false

    // Cache of latest detections for pinning
    private var latestDetections: List<DetectionResult> = emptyList()
    private var lastAutoLoggedPoint: GeoPoint? = null

    // Temporal smoothing for Camera HUD (prevents flashy UI jumps)
    private var lastDetectionTimeMs: Long = 0L
    private var lastDetectedAdvice: DiseaseAdvice? = null
    private var lastDetectedConfidence: Float = 0f

    // Live camera only reports a result after lettuce is found in several frames in a row,
    // so a single-frame misfire on a non-lettuce object is never shown or pinned.
    // Touched only on the camera analyzer thread.
    private var stableFrameCount: Int = 0

    private val importModelLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { handleImportModel(it) }
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            startCamera()
        } else {
            Toast.makeText(this, "Camera permission is required for live scanning", Toast.LENGTH_SHORT).show()
            binding.tabLayout.getTabAt(0)?.select()
        }
    }

    private val requestLocationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] ?: false
        val coarseGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] ?: false
        if (fineGranted || coarseGranted) {
            startLocationTracking()
        } else {
            updateGpsStatusUI(null, "Location permission denied")
        }
    }

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { processImageUri(it) }
    }

    private val takePhotoLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap: Bitmap? ->
        bitmap?.let { processBitmap(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        cameraExecutor = Executors.newSingleThreadExecutor()
        locationTracker = LocationTracker(this)
        plantRepository = PlantFieldRepository(this)
        modelManager = ModelManager(this)

        initDetector()
        setupUI()
        setupLocation()
    }

    private fun initDetector(targetModel: ModelItem? = null) {
        val model = targetModel ?: modelManager.getActiveModel()
        binding.progressBar.visibility = View.VISIBLE
        val threshold = binding.sliderConfidence.value
        lifecycleScope.launch(Dispatchers.Default) {
            try {
                val newDetector = LettuceDetector(applicationContext, model, confidenceThreshold = threshold)
                detector?.close()
                detector = newDetector

                withContext(Dispatchers.Main) {
                    binding.progressBar.visibility = View.GONE
                    refreshModelManagerUI()
                    // Re-run test image if one is currently loaded
                    currentTestBitmap?.let { bmp ->
                        if (binding.pictureContainer.visibility == View.VISIBLE) {
                            analyzeTestImage(bmp)
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    binding.progressBar.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "Failed to load model: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setupUI() {
        // Navigation Drawer Toggle (Hamburger Icon)
        binding.topAppBar.setNavigationOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }

        // Tab Switcher between active modes
        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                if (isUpdatingTabsInternally) return
                when (currentWorkspace) {
                    AppWorkspace.NORMAL -> {
                        when (tab?.position) {
                            0 -> switchToCameraMode()
                            1 -> switchToFieldMapMode()
                            2 -> switchToPinnedPlantsMode()
                        }
                    }
                    AppWorkspace.TEST -> {
                        when (tab?.position) {
                            0 -> switchToPictureMode()
                            1 -> switchToModelManagerMode()
                        }
                    }
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        // Sidebar Mode / Workspace Selectors
        binding.cardSidebarNormalMode.setOnClickListener {
            switchWorkspace(AppWorkspace.NORMAL, 0)
        }

        binding.cardSidebarTestMode.setOnClickListener {
            switchWorkspace(AppWorkspace.TEST, 0)
        }

        // Sidebar Navigation Buttons
        binding.navBtnLiveCamera.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (currentWorkspace != AppWorkspace.NORMAL) {
                switchWorkspace(AppWorkspace.NORMAL, 0)
            } else {
                binding.tabLayout.getTabAt(0)?.select()
                switchToCameraMode()
            }
        }

        binding.navBtnFieldMap.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (currentWorkspace != AppWorkspace.NORMAL) {
                switchWorkspace(AppWorkspace.NORMAL, 1)
            } else {
                binding.tabLayout.getTabAt(1)?.select()
                switchToFieldMapMode()
            }
        }

        binding.navBtnPinnedPlants.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (currentWorkspace != AppWorkspace.NORMAL) {
                switchWorkspace(AppWorkspace.NORMAL, 2)
            } else {
                binding.tabLayout.getTabAt(2)?.select()
                switchToPinnedPlantsMode()
            }
        }

        binding.navBtnPictureMode.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (currentWorkspace != AppWorkspace.TEST) {
                switchWorkspace(AppWorkspace.TEST, 0)
            } else {
                binding.tabLayout.getTabAt(0)?.select()
                switchToPictureMode()
            }
        }

        binding.navBtnModelManager.setOnClickListener {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
            if (currentWorkspace != AppWorkspace.TEST) {
                switchWorkspace(AppWorkspace.TEST, 1)
            } else {
                binding.tabLayout.getTabAt(1)?.select()
                switchToModelManagerMode()
            }
        }

        // AI Model Manager Import Button
        binding.btnImportModel.setOnClickListener {
            importModelLauncher.launch("*/*")
        }

        // Picture Mode Action Buttons
        binding.btnSelectPicture.setOnClickListener {
            pickImageLauncher.launch("image/*")
        }

        binding.btnCapturePhoto.setOnClickListener {
            takePhotoLauncher.launch(null)
        }

        binding.btnLoadSample.setOnClickListener {
            loadBundledSampleImage()
        }

        binding.btnPinPicturePlant.setOnClickListener {
            pinCurrentDetectionsToMap()
        }

        // Camera Mode Action Buttons
        binding.btnPinCameraPlant.setOnClickListener {
            pinCurrentDetectionsToMap()
        }

        binding.btnToggleFlashlight.setOnClickListener {
            toggleFlashlight()
        }

        // Field Map Controls
        binding.btnCenterMap.setOnClickListener {
            binding.fieldMapView.resetView()
        }

        binding.btnSimulateWalk.setOnClickListener {
            simulateFieldWalk()
        }

        binding.btnClearField.setOnClickListener {
            confirmClearField()
        }

        binding.fieldMapView.onPlantSelected = { plant ->
            showPlantDetailDialog(plant)
        }

        // Pinned Plants RecyclerView Setup
        pinnedPlantAdapter = PinnedPlantAdapter(
            onPlantClick = { plant -> showPlantDetailDialog(plant) },
            onPlantDelete = { plant -> confirmDeleteSpecificPlant(plant) }
        )
        binding.recyclerPinnedPlants.layoutManager = LinearLayoutManager(this)
        binding.recyclerPinnedPlants.adapter = pinnedPlantAdapter

        // Sensitivity / Confidence Threshold Sliders (Synced between Picture and Camera modes)
        binding.sliderConfidence.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.sliderCameraConfidence.value = value
            }
            val percentage = (value * 100).toInt()
            binding.tvThresholdLabel.text = "Confidence Threshold: $percentage%"
            binding.tvCameraThresholdLabel.text = "Sens: $percentage%"
            detector?.confidenceThreshold = value

            // Re-run detection on current test image in real-time
            currentTestBitmap?.let { bmp ->
                analyzeTestImage(bmp)
            }
        }

        binding.sliderCameraConfidence.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                binding.sliderConfidence.value = value
            }
            val percentage = (value * 100).toInt()
            binding.tvCameraThresholdLabel.text = "Sens: $percentage%"
            binding.tvThresholdLabel.text = "Confidence Threshold: $percentage%"
            detector?.confidenceThreshold = value
        }

        binding.btnCameraInfo.setOnClickListener {
            showDiseaseGuideDialog()
        }

        // Top App Bar Menu
        binding.topAppBar.setOnMenuItemClickListener { menuItem ->
            if (menuItem.itemId == R.id.action_info) {
                showDiseaseGuideDialog()
                true
            } else {
                false
            }
        }

        // Start in Normal (Field) Workspace by default
        switchWorkspace(AppWorkspace.NORMAL, 0)
    }

    private fun setupLocation() {
        binding.tvGpsAction.setOnClickListener {
            requestLocationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }

        binding.btnRecalibrateGps.setOnClickListener {
            triggerGpsRecalibration()
        }

        if (locationTracker.hasPermission()) {
            startLocationTracking()
        } else {
            requestLocationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    private fun triggerGpsRecalibration() {
        if (!locationTracker.hasPermission()) {
            Toast.makeText(this, "Location permission required", Toast.LENGTH_SHORT).show()
            return
        }
        if (!locationTracker.isGpsEnabled()) {
            Toast.makeText(this, "Please enable GPS on device", Toast.LENGTH_SHORT).show()
            return
        }
        if (locationTracker.isCalibrating) return

        binding.btnRecalibrateGps.isEnabled = false
        binding.btnRecalibrateGps.text = "⏳ 0/4..."
        binding.btnRecalibrateGps.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))

        locationTracker.recalibrate(
            targetSamples = 4,
            onProgress = { gathered, total, currentAcc ->
                runOnUiThread {
                    binding.btnRecalibrateGps.text = "⏳ $gathered/$total"
                    binding.tvGpsStatus.text = String.format(
                        Locale.US,
                        "🔄 Calibrating GPS... (%d/%d fixes, ±%.1fm)",
                        gathered,
                        total,
                        currentAcc
                    )
                    binding.tvGpsStatus.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.color_healthy))
                }
            },
            onComplete = { calibratedPoint ->
                runOnUiThread {
                    binding.btnRecalibrateGps.isEnabled = true
                    binding.btnRecalibrateGps.text = "🔄 Calibrate"
                    binding.btnRecalibrateGps.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_green))

                    updateGpsStatusUI(calibratedPoint)
                    binding.fieldMapView.updateUserLocation(calibratedPoint)
                    Toast.makeText(
                        this@MainActivity,
                        String.format(Locale.US, "🎯 GPS Calibrated! Accuracy: ±%.1fm", calibratedPoint.accuracy),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun startLocationTracking() {
        if (!locationTracker.isGpsEnabled()) {
            updateGpsStatusUI(null, "GPS is turned off on device")
            return
        }

        updateGpsStatusUI(null, "Acquiring satellite lock...")
        locationTracker.startTracking { point ->
            runOnUiThread {
                updateGpsStatusUI(point)
                binding.fieldMapView.updateUserLocation(point)

                // Automatic Spatial Logging during Live Camera:
                // If viewing a live plant, and user has walked > 2 meters from last logged plant
                if (isCameraActive && latestDetections.isNotEmpty()) {
                    checkAndAutoLogPlant(point)
                }
            }
        }
    }

    private fun updateGpsStatusUI(point: GeoPoint?, statusMessage: String? = null) {
        if (locationTracker.isCalibrating) return

        if (point != null) {
            val satInfo = if (point.satellitesUsed > 0) " • ${point.satellitesUsed} Sats" else ""
            val calPrefix = if (point.isCalibrated) "🎯" else "📍"
            binding.tvGpsStatus.text = String.format(
                Locale.US,
                "$calPrefix GPS: %.5f, %.5f (±%.1fm%s)",
                point.latitude,
                point.longitude,
                point.accuracy,
                satInfo
            )
            binding.tvGpsStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.tvGpsAction.visibility = View.GONE
            binding.btnRecalibrateGps.visibility = View.VISIBLE
        } else {
            binding.tvGpsStatus.text = "📍 GPS: ${statusMessage ?: "Connecting..."}"
            binding.tvGpsStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            val hasPerm = locationTracker.hasPermission()
            binding.tvGpsAction.visibility = if (!hasPerm) View.VISIBLE else View.GONE
            binding.btnRecalibrateGps.visibility = if (hasPerm && locationTracker.isGpsEnabled()) View.VISIBLE else View.GONE
        }
    }

    private fun switchWorkspace(workspace: AppWorkspace, initialTabIndex: Int = 0) {
        currentWorkspace = workspace
        isUpdatingTabsInternally = true
        binding.tabLayout.removeAllTabs()

        if (workspace == AppWorkspace.NORMAL) {
            // Normal (Field) Workspace: Live Camera, Field Map & Pinned Plants
            binding.cardSidebarNormalMode.strokeColor = ContextCompat.getColor(this, R.color.color_healthy)
            binding.cardSidebarNormalMode.strokeWidth = dpToPx(2f)
            binding.badgeNormalActive.visibility = View.VISIBLE

            binding.cardSidebarTestMode.strokeColor = ContextCompat.getColor(this, R.color.divider_color)
            binding.cardSidebarTestMode.strokeWidth = dpToPx(1f)
            binding.badgeTestActive.visibility = View.GONE

            binding.layoutNormalModeNav.visibility = View.VISIBLE
            binding.layoutTestModeNav.visibility = View.GONE

            binding.topAppBar.subtitle = "Normal Mode • Camera, Map & Gallery"

            binding.tabLayout.addTab(binding.tabLayout.newTab().setText("📷 Live Camera"))
            binding.tabLayout.addTab(binding.tabLayout.newTab().setText("🗺️ Field Map"))
            binding.tabLayout.addTab(binding.tabLayout.newTab().setText("📸 Pinned Plants"))

            isUpdatingTabsInternally = false
            binding.tabLayout.getTabAt(initialTabIndex)?.select()
            when (initialTabIndex) {
                0 -> switchToCameraMode()
                1 -> switchToFieldMapMode()
                2 -> switchToPinnedPlantsMode()
            }
        } else {
            // Test (Lab) Workspace: Picture Inspection & AI Model Management
            binding.cardSidebarNormalMode.strokeColor = ContextCompat.getColor(this, R.color.divider_color)
            binding.cardSidebarNormalMode.strokeWidth = dpToPx(1f)
            binding.badgeNormalActive.visibility = View.GONE

            binding.cardSidebarTestMode.strokeColor = ContextCompat.getColor(this, R.color.color_healthy)
            binding.cardSidebarTestMode.strokeWidth = dpToPx(2f)
            binding.badgeTestActive.visibility = View.VISIBLE

            binding.layoutNormalModeNav.visibility = View.GONE
            binding.layoutTestModeNav.visibility = View.VISIBLE

            binding.topAppBar.subtitle = "Test Mode • Images & AI Models"

            binding.tabLayout.addTab(binding.tabLayout.newTab().setText("🖼️ Picture Test"))
            binding.tabLayout.addTab(binding.tabLayout.newTab().setText("🧠 AI Models"))

            isUpdatingTabsInternally = false
            binding.tabLayout.getTabAt(initialTabIndex)?.select()
            if (initialTabIndex == 0) switchToPictureMode() else switchToModelManagerMode()
        }
    }

    private fun switchToPictureMode() {
        isCameraActive = false
        binding.cameraContainer.visibility = View.GONE
        binding.fieldMapContainer.visibility = View.GONE
        binding.pinnedPlantsContainer.visibility = View.GONE
        binding.modelManagerContainer.visibility = View.GONE
        binding.pictureContainer.visibility = View.VISIBLE
        binding.diagnosticCard.visibility = View.VISIBLE
        stopCamera()
    }

    private fun switchToCameraMode() {
        isCameraActive = true
        binding.pictureContainer.visibility = View.GONE
        binding.fieldMapContainer.visibility = View.GONE
        binding.pinnedPlantsContainer.visibility = View.GONE
        binding.modelManagerContainer.visibility = View.GONE
        binding.cameraContainer.visibility = View.VISIBLE
        // Diagnostic card is strictly for Picture mode; keep GONE in Camera mode to prevent resizing flashes
        binding.diagnosticCard.visibility = View.GONE

        // Reset Camera HUD text
        binding.tvCameraDiseaseBadge.text = "🔍 Scanning for lettuce..."
        binding.tvCameraDiseaseBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        binding.tvCameraConfidence.text = ""

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun switchToFieldMapMode() {
        isCameraActive = false
        binding.pictureContainer.visibility = View.GONE
        binding.cameraContainer.visibility = View.GONE
        binding.pinnedPlantsContainer.visibility = View.GONE
        binding.modelManagerContainer.visibility = View.GONE
        binding.fieldMapContainer.visibility = View.VISIBLE
        binding.diagnosticCard.visibility = View.GONE
        stopCamera()

        refreshFieldMap()
    }

    private fun switchToPinnedPlantsMode() {
        isCameraActive = false
        binding.pictureContainer.visibility = View.GONE
        binding.cameraContainer.visibility = View.GONE
        binding.fieldMapContainer.visibility = View.GONE
        binding.modelManagerContainer.visibility = View.GONE
        binding.diagnosticCard.visibility = View.GONE
        binding.pinnedPlantsContainer.visibility = View.VISIBLE
        stopCamera()

        refreshPinnedPlants()
    }

    private fun refreshPinnedPlants() {
        val plants = plantRepository.getAllPlants()
        val total = plants.size
        val healthyCount = plants.count { it.diseaseType.equals("healthy", ignoreCase = true) }
        val powderyCount = plants.count { it.diseaseType.equals("powdery_mildew", ignoreCase = true) }

        binding.tvPinnedStatsBreakdown.text = if (total > 0) {
            String.format(
                Locale.US,
                "Total: %d pinned plants (🟢 %d healthy, 🟠 %d powdery)\nTap any card to inspect photo, GPS, and date/time.",
                total, healthyCount, powderyCount
            )
        } else {
            "Total: 0 pinned plants\nTap any card to inspect photo, GPS, and date/time."
        }

        if (plants.isEmpty()) {
            binding.pinnedEmptyStateView.visibility = View.VISIBLE
            binding.recyclerPinnedPlants.visibility = View.GONE
        } else {
            binding.pinnedEmptyStateView.visibility = View.GONE
            binding.recyclerPinnedPlants.visibility = View.VISIBLE
            pinnedPlantAdapter.submitList(plants)
        }
    }

    private fun switchToModelManagerMode() {
        isCameraActive = false
        binding.pictureContainer.visibility = View.GONE
        binding.cameraContainer.visibility = View.GONE
        binding.fieldMapContainer.visibility = View.GONE
        binding.pinnedPlantsContainer.visibility = View.GONE
        binding.diagnosticCard.visibility = View.GONE
        binding.modelManagerContainer.visibility = View.VISIBLE
        stopCamera()

        refreshModelManagerUI()
    }

    private fun refreshModelManagerUI() {
        if (!::modelManager.isInitialized) return
        val activeModel = modelManager.getActiveModel()
        val isGpu = detector?.isGpuAccelerated ?: false

        binding.tvActiveModelName.text = activeModel.displayName
        binding.tvActiveEngineBadge.text = if (isGpu) "GPU ACCELERATED" else "CPU THREADED"
        binding.tvActiveModelSpecs.text = "Input: ${activeModel.inputShape}  •  Output: ${activeModel.outputShape}  •  Size: ${activeModel.getFormattedSize()}"

        binding.tvSidebarActiveModel.text = "🧠 Active: ${activeModel.displayName}"
        binding.tvSidebarGpuStatus.text = if (isGpu) "⚡ GPU Acceleration Active (OpenCL)" else "⚙️ CPU Multi-threading Active"

        // Populate dynamic models list
        binding.modelsListContainer.removeAllViews()
        val allModels = modelManager.getAllModels()

        for (model in allModels) {
            val cardBinding = ItemModelCardBinding.inflate(layoutInflater, binding.modelsListContainer, false)
            val isActive = model.id == activeModel.id

            cardBinding.tvModelName.text = model.displayName
            cardBinding.tvModelFileName.text = "${model.fileName} (${model.getFormattedSize()})"
            cardBinding.tvModelTensorSpecs.text = "Input: ${model.inputShape}  •  Output: ${model.outputShape}"

            if (model.isAsset) {
                cardBinding.tvModelTypeDesc.text = "Built-in System Model • Powdery Mildew, Healthy"
                cardBinding.btnDeleteModel.visibility = View.GONE
            } else {
                val dateStr = SimpleDateFormat("MMM dd, yyyy", Locale.getDefault()).format(Date(model.addedTimestamp))
                cardBinding.tvModelTypeDesc.text = "Custom User Model • Imported: $dateStr"
                cardBinding.btnDeleteModel.visibility = View.VISIBLE
                cardBinding.btnDeleteModel.setOnClickListener {
                    confirmDeleteModel(model)
                }
            }

            if (isActive) {
                cardBinding.badgeActiveModel.visibility = View.VISIBLE
                cardBinding.btnActivateModel.visibility = View.GONE
                cardBinding.cardModelItem.strokeColor = ContextCompat.getColor(this, R.color.color_healthy)
                cardBinding.cardModelItem.strokeWidth = dpToPx(1.5f)
            } else {
                cardBinding.badgeActiveModel.visibility = View.GONE
                cardBinding.btnActivateModel.visibility = View.VISIBLE
                cardBinding.cardModelItem.strokeColor = ContextCompat.getColor(this, R.color.divider_color)
                cardBinding.cardModelItem.strokeWidth = dpToPx(1f)

                cardBinding.btnActivateModel.setOnClickListener {
                    activateModel(model)
                }
            }

            binding.modelsListContainer.addView(cardBinding.root)
        }
    }

    private fun handleImportModel(uri: Uri) {
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            val fileName = queryFileName(uri) ?: "custom_model.tflite"
            val result = modelManager.importModel(uri, fileName)

            withContext(Dispatchers.Main) {
                binding.progressBar.visibility = View.GONE
                result.onSuccess { newModel ->
                    Toast.makeText(this@MainActivity, "Successfully imported: ${newModel.displayName}", Toast.LENGTH_SHORT).show()
                    activateModel(newModel)
                }.onFailure { error ->
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Model Import Failed")
                        .setMessage("Could not import TFLite model:\n${error.localizedMessage ?: error.message}")
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    private fun queryFileName(uri: Uri): String? {
        if (uri.scheme == "content") {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) return cursor.getString(index)
                }
            }
        }
        return uri.path?.substringAfterLast('/')
    }

    private fun activateModel(model: ModelItem) {
        modelManager.setActiveModelId(model.id)
        initDetector(model)
        Toast.makeText(this, "Active model set to: ${model.displayName}", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDeleteModel(model: ModelItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Remove AI Model?")
            .setMessage("Are you sure you want to delete '${model.displayName}'? This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                val deleted = modelManager.deleteModel(model.id)
                if (deleted) {
                    Toast.makeText(this, "Model deleted", Toast.LENGTH_SHORT).show()
                    initDetector()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dpToPx(dp: Float): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (binding.drawerLayout.isDrawerOpen(GravityCompat.START)) {
            binding.drawerLayout.closeDrawer(GravityCompat.START)
        } else {
            super.onBackPressed()
        }
    }

    private fun refreshFieldMap() {
        val plants = plantRepository.getAllPlants()
        val userLoc = locationTracker.getCurrentPoint()
        binding.fieldMapView.setFieldData(plants, userLoc)

        // Calculate disease stats
        val total = plants.size
        val healthyCount = plants.count { it.diseaseType.equals("healthy", ignoreCase = true) }
        val powderyCount = plants.count { it.diseaseType.equals("powdery_mildew", ignoreCase = true) }

        val hPct = if (total > 0) (healthyCount * 100) / total else 0
        val pPct = if (total > 0) (powderyCount * 100) / total else 0

        binding.tvFieldStatsBreakdown.text = String.format(
            Locale.US,
            "Total Mapped: %d plants\n🟢 Healthy: %d (%d%%) | 🟠 Powdery: %d (%d%%)",
            total, healthyCount, hPct, powderyCount, pPct
        )
    }

    private fun checkAndAutoLogPlant(currentPoint: GeoPoint) {
        val lastPoint = lastAutoLoggedPoint
        if (lastPoint != null) {
            val dist = LocationTracker.distanceMeters(lastPoint, currentPoint)
            if (dist < 2.0f) {
                return // Less than 2 meters from last logged plant; prevent duplicate spam
            }
        }

        // Log highest priority detection
        val target = getPrimaryDetection(latestDetections) ?: return
        val imagePath = savePlantBitmap(latestCameraBitmap)
        savePlant(currentPoint.latitude, currentPoint.longitude, target.label, target.confidence, imagePath)
        lastAutoLoggedPoint = currentPoint
        Toast.makeText(this, "📍 Auto-pinned ${target.label} to field map", Toast.LENGTH_SHORT).show()
    }

    private fun pinCurrentDetectionsToMap() {
        val target = getPrimaryDetection(latestDetections)
        if (target == null) {
            Toast.makeText(this, "No lettuce detected to pin", Toast.LENGTH_SHORT).show()
            return
        }

        val point = locationTracker.getCurrentPoint()
        val lat: Double
        val lng: Double

        if (point != null) {
            lat = point.latitude
            lng = point.longitude
        } else {
            // Default reference point if indoors and GPS searching
            lat = 13.7563
            lng = 100.5018
            Toast.makeText(this, "Acquiring GPS... Using standard reference", Toast.LENGTH_SHORT).show()
        }

        val sourceBmp = if (isCameraActive) latestCameraBitmap else currentTestBitmap
        val imagePath = savePlantBitmap(sourceBmp)

        savePlant(lat, lng, target.label, target.confidence, imagePath)
        Toast.makeText(this, "📍 Pinned ${target.label} (${(target.confidence * 100).toInt()}%) to Field Map!", Toast.LENGTH_SHORT).show()
    }

    private fun savePlant(lat: Double, lng: Double, label: String, confidence: Float, imagePath: String? = null) {
        val plant = MappedPlant(
            latitude = lat,
            longitude = lng,
            diseaseType = label,
            confidence = confidence,
            timestamp = System.currentTimeMillis(),
            imagePath = imagePath
        )
        plantRepository.addPlant(plant)
    }

    private fun savePlantBitmap(bitmap: Bitmap?): String? {
        if (bitmap == null) return null
        return try {
            val photosDir = File(filesDir, "plant_photos")
            if (!photosDir.exists()) {
                photosDir.mkdirs()
            }
            val file = File(photosDir, "plant_${System.currentTimeMillis()}_${(1000..9999).random()}.jpg")
            val maxDim = 800
            val width = bitmap.width
            val height = bitmap.height
            val scaled = if (width > maxDim || height > maxDim) {
                val ratio = width.toFloat() / height.toFloat()
                val newWidth: Int
                val newHeight: Int
                if (ratio > 1) {
                    newWidth = maxDim
                    newHeight = (maxDim / ratio).toInt()
                } else {
                    newHeight = maxDim
                    newWidth = (maxDim * ratio).toInt()
                }
                Bitmap.createScaledBitmap(bitmap, newWidth, newHeight, true)
            } else {
                bitmap
            }

            FileOutputStream(file).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                out.flush()
            }
            file.absolutePath
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun getPrimaryDetection(results: List<DetectionResult>): DetectionResult? {
        if (results.isEmpty()) return null
        return results.filter { it.label.equals("Powdery_mildew", ignoreCase = true) }.maxByOrNull { it.confidence }
            ?: results.maxByOrNull { it.confidence }
            ?: results.first()
    }

    private fun simulateFieldWalk() {
        val userLoc = locationTracker.getCurrentPoint()
        val baseLat = userLoc?.latitude ?: 13.756300
        val baseLng = userLoc?.longitude ?: 100.501800

        // Extract bundled sample lettuce image so simulated plants have real photos
        val sampleBitmap = try {
            assets.open("sample_lettuce.png").use { BitmapFactory.decodeStream(it) }
        } catch (e: Exception) {
            null
        }
        val samplePhotoPath = savePlantBitmap(sampleBitmap)

        // Create 6 plants along a realistic farm crop row (spaced ~1.8m apart)
        val now = System.currentTimeMillis()
        val simulated = listOf(
            MappedPlant(latitude = baseLat, longitude = baseLng, diseaseType = "healthy", confidence = 0.95f, timestamp = now, imagePath = samplePhotoPath),
            MappedPlant(latitude = baseLat + 0.000020, longitude = baseLng + 0.000015, diseaseType = "healthy", confidence = 0.92f, timestamp = now + 1000, imagePath = samplePhotoPath),
            MappedPlant(latitude = baseLat + 0.000040, longitude = baseLng + 0.000030, diseaseType = "Powdery_mildew", confidence = 0.88f, timestamp = now + 2000, imagePath = samplePhotoPath),
            MappedPlant(latitude = baseLat + 0.000060, longitude = baseLng + 0.000045, diseaseType = "healthy", confidence = 0.91f, timestamp = now + 3000, imagePath = samplePhotoPath),
            MappedPlant(latitude = baseLat + 0.000080, longitude = baseLng + 0.000060, diseaseType = "Powdery_mildew", confidence = 0.84f, timestamp = now + 4000, imagePath = samplePhotoPath),
            MappedPlant(latitude = baseLat + 0.000100, longitude = baseLng + 0.000075, diseaseType = "healthy", confidence = 0.96f, timestamp = now + 5000, imagePath = samplePhotoPath)
        )

        simulated.forEach { plantRepository.addPlant(it) }
        refreshFieldMap()
        binding.fieldMapView.resetView()
        Toast.makeText(this, "Simulated 6 crop row plants on field grid!", Toast.LENGTH_SHORT).show()
    }

    private fun confirmClearField() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear Field Map?")
            .setMessage("This will remove all mapped lettuce plants from the database.")
            .setPositiveButton("Clear") { _, _ ->
                plantRepository.clearAllPlants()
                refreshFieldMap()
                refreshPinnedPlants()
                binding.fieldMapView.resetView()
                Toast.makeText(this, "Field map cleared", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPlantDetailDialog(plant: MappedPlant) {
        val dialogBinding = DialogPlantDetailBinding.inflate(layoutInflater)
        val dateStr = SimpleDateFormat("MMM dd, yyyy HH:mm:ss", Locale.getDefault()).format(Date(plant.timestamp))
        val advice = DiseaseKnowledgeBase.getAdviceForLabel(plant.diseaseType)
        val confPercent = (plant.confidence * 100).toInt()

        dialogBinding.tvDialogPlantTitle.text = "Plant #${plant.id}"
        dialogBinding.tvDialogConfidence.text = "$confPercent% Match"
        dialogBinding.tvDialogCondition.text = advice.title
        dialogBinding.tvDialogCondition.setTextColor(advice.badgeColor)
        dialogBinding.cardDialogImageFrame.strokeColor = advice.badgeColor

        dialogBinding.tvDialogTimestamp.text = dateStr
        dialogBinding.tvDialogCoordinates.text = String.format(Locale.US, "%.6f, %.6f", plant.latitude, plant.longitude)
        dialogBinding.tvDialogAdvice.text = advice.managementTips

        // Load plant image if available, else show default cartoon lettuce
        val imagePath = plant.imagePath
        if (!imagePath.isNullOrEmpty() && File(imagePath).exists()) {
            val bitmap = PinnedPlantAdapter.loadSampledBitmap(imagePath, 800, 800)
            if (bitmap != null) {
                dialogBinding.ivDialogPlantPhoto.setImageBitmap(bitmap)
            } else {
                dialogBinding.ivDialogPlantPhoto.setImageResource(R.drawable.ic_lettuce_cartoon)
            }
        } else {
            dialogBinding.ivDialogPlantPhoto.setImageResource(R.drawable.ic_lettuce_cartoon)
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()

        dialogBinding.btnDialogViewOnMap.setOnClickListener {
            dialog.dismiss()
            if (currentWorkspace != AppWorkspace.NORMAL) {
                switchWorkspace(AppWorkspace.NORMAL, 1)
            } else {
                binding.tabLayout.getTabAt(1)?.select()
                switchToFieldMapMode()
            }
            binding.fieldMapView.centerOnPlant(plant)
        }

        dialogBinding.btnDialogDelete.setOnClickListener {
            confirmDeleteSpecificPlant(plant) {
                dialog.dismiss()
            }
        }

        dialogBinding.btnDialogClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun confirmDeleteSpecificPlant(plant: MappedPlant, onDeleted: (() -> Unit)? = null) {
        val label = plant.displayLabel
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Plant #${plant.id}?")
            .setMessage("Are you sure you want to remove this pinned $label plant (#${plant.id})? This cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                // Clean up photo file if present in app photos folder
                plant.imagePath?.let { path ->
                    try {
                        val file = File(path)
                        if (file.exists() && path.contains("plant_photos")) {
                            file.delete()
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }

                plantRepository.deletePlant(plant.id)
                binding.fieldMapView.clearSelection()
                refreshFieldMap()
                refreshPinnedPlants()

                Toast.makeText(this, "Plant #${plant.id} deleted", Toast.LENGTH_SHORT).show()
                onDeleted?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadBundledSampleImage() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val inputStream = assets.open("sample_lettuce.png")
                val bitmap = BitmapFactory.decodeStream(inputStream)
                inputStream.close()

                withContext(Dispatchers.Main) {
                    if (bitmap != null) {
                        processBitmap(bitmap)
                    } else {
                        Toast.makeText(this@MainActivity, "Sample image could not be loaded", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Error loading sample: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showDiseaseGuideDialog() {
        val message = StringBuilder().apply {
            append("🥬 HEALTHY LETTUCE\n")
            append("• Uniform vibrant green foliage without yellowing or powdery spots.\n\n")
            append("🟠 POWDERY MILDEW (Golovinomyces sp.)\n")
            append("• White powdery talc-like fungal patches across upper leaf surfaces.\n")
            append("• Treatment: Potassium bicarbonate, sulfur sprays, increase plant spacing.\n\n")
            append("ℹ️ This app reports only Healthy and Powdery Mildew. Other diseases and non-lettuce objects show no result.")
        }.toString()

        MaterialAlertDialogBuilder(this)
            .setTitle("Lettuce Disease Guide")
            .setMessage(message)
            .setPositiveButton("Got It", null)
            .show()
    }

    private fun processImageUri(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                // Phone photos are stored sideways with an EXIF orientation tag; rotate them upright
                // so the model sees the same orientation as the live camera.
                val bitmap = decoded?.let { bmp ->
                    val degrees = contentResolver.openInputStream(uri)?.use { stream ->
                        when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                            else -> 0f
                        }
                    } ?: 0f
                    if (degrees == 0f) bmp
                    else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(degrees) }, true)
                }

                withContext(Dispatchers.Main) {
                    if (bitmap != null) {
                        processBitmap(bitmap)
                    } else {
                        Toast.makeText(this@MainActivity, "Could not decode selected image", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Error loading image: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun processBitmap(bitmap: Bitmap) {
        currentTestBitmap = bitmap
        binding.emptyStateView.visibility = View.GONE
        binding.testImageView.setImageBitmap(bitmap)
        analyzeTestImage(bitmap)
    }

    private fun analyzeTestImage(bitmap: Bitmap) {
        val det = detector ?: return
        binding.progressBar.visibility = View.VISIBLE

        lifecycleScope.launch(Dispatchers.Default) {
            val results = det.detect(bitmap)
            latestDetections = results

            withContext(Dispatchers.Main) {
                binding.progressBar.visibility = View.GONE
                binding.pictureOverlayView.setResults(results)
                updateDiagnosisCard(results)
            }
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val preview = Preview.Builder().build().also {
                it.surfaceProvider = binding.cameraPreview.surfaceProvider
            }

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor ?: Executors.newSingleThreadExecutor()) { imageProxy ->
                if (isCameraActive) {
                    analyzeCameraFrame(imageProxy)
                } else {
                    imageProxy.close()
                }
            }

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalysis
                )
                if (isTorchOn) {
                    camera?.cameraControl?.enableTorch(true)
                }
            } catch (exc: Exception) {
                exc.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeCameraFrame(imageProxy: ImageProxy) {
        val det = detector
        if (det == null) {
            imageProxy.close()
            return
        }

        try {
            val bitmap = imageProxyToBitmap(imageProxy)
            latestCameraBitmap = bitmap
            val rawResults = det.detect(bitmap)
            stableFrameCount = if (rawResults.isEmpty()) 0 else stableFrameCount + 1
            val results = if (stableFrameCount >= REQUIRED_STABLE_FRAMES) rawResults else emptyList()
            latestDetections = results

            runOnUiThread {
                if (isCameraActive) {
                    binding.cameraOverlayView.setResults(results)
                    updateCameraFloatingHud(results)
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            imageProxy.close()
        }
    }

    private fun imageProxyToBitmap(imageProxy: ImageProxy): Bitmap {
        val bitmap = Bitmap.createBitmap(
            imageProxy.width,
            imageProxy.height,
            Bitmap.Config.ARGB_8888
        )
        val buffer = imageProxy.planes[0].buffer
        buffer.rewind()
        bitmap.copyPixelsFromBuffer(buffer)

        val rotationDegrees = imageProxy.imageInfo.rotationDegrees
        return if (rotationDegrees != 0) {
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } else {
            bitmap
        }
    }

    private fun updateDiagnosisCard(results: List<DetectionResult>) {
        if (results.isEmpty()) {
            binding.tvDiagnosisBadge.text = "No Lettuce Detected"
            binding.tvDiagnosisBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.tvConfidenceScore.text = "--%"
            binding.tvDiagnosisDetails.text = "Position the camera closer to the lettuce foliage or adjust sensitivity threshold."
            binding.tvCareGuide.visibility = View.GONE
            return
        }

        val primaryResult = getPrimaryDetection(results) ?: results.first()
        val advice = DiseaseKnowledgeBase.getAdviceForLabel(primaryResult.label)
        val scorePercent = (primaryResult.confidence * 100).toInt()

        binding.tvDiagnosisBadge.text = advice.title
        binding.tvDiagnosisBadge.setTextColor(advice.badgeColor)
        binding.tvConfidenceScore.text = "$scorePercent%"
        binding.tvConfidenceScore.setTextColor(advice.badgeColor)

        val countText = if (results.size > 1) " (${results.size} leaves detected)" else ""
        binding.tvDiagnosisDetails.text = "${advice.description}$countText"

        binding.tvCareGuide.visibility = View.VISIBLE
        binding.tvCareGuide.text = "Recommendations:\n${advice.managementTips}"
    }

    private fun updateCameraFloatingHud(results: List<DetectionResult>) {
        val now = SystemClock.uptimeMillis()
        if (results.isNotEmpty()) {
            val primary = getPrimaryDetection(results) ?: results.first()
            val advice = DiseaseKnowledgeBase.getAdviceForLabel(primary.label)
            val scorePercent = (primary.confidence * 100).toInt()

            lastDetectionTimeMs = now
            lastDetectedAdvice = advice
            lastDetectedConfidence = primary.confidence

            val countText = if (results.size > 1) " (${results.size}x)" else ""
            binding.tvCameraDiseaseBadge.text = "${advice.title}$countText"
            binding.tvCameraDiseaseBadge.setTextColor(advice.badgeColor)
            binding.tvCameraConfidence.text = "$scorePercent%"
            binding.tvCameraConfidence.setTextColor(advice.badgeColor)
        } else {
            // Apply 600ms temporal smoothing hold time to eliminate rapid flashing/blinking
            if (now - lastDetectionTimeMs > 600L) {
                binding.tvCameraDiseaseBadge.text = "🔍 Scanning for lettuce..."
                binding.tvCameraDiseaseBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                binding.tvCameraConfidence.text = ""
            }
        }
    }

    private fun stopCamera() {
        try {
            if (isTorchOn) {
                camera?.cameraControl?.enableTorch(false)
                isTorchOn = false
                updateFlashlightButtonUI()
            }
            camera = null
            val cameraProvider = ProcessCameraProvider.getInstance(this).get()
            cameraProvider.unbindAll()
            binding.cameraOverlayView.clear()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun toggleFlashlight() {
        val cam = camera
        if (cam == null) {
            Toast.makeText(this, "Camera is initializing...", Toast.LENGTH_SHORT).show()
            return
        }
        if (!cam.cameraInfo.hasFlashUnit()) {
            Toast.makeText(this, "Flashlight not supported on this device", Toast.LENGTH_SHORT).show()
            return
        }

        isTorchOn = !isTorchOn
        cam.cameraControl.enableTorch(isTorchOn)
        updateFlashlightButtonUI()
    }

    private fun updateFlashlightButtonUI() {
        if (isTorchOn) {
            binding.btnToggleFlashlight.setImageResource(R.drawable.ic_flashlight_on)
            binding.btnToggleFlashlight.imageTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            binding.btnToggleFlashlight.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFD600"))
        } else {
            binding.btnToggleFlashlight.setImageResource(R.drawable.ic_flashlight_off)
            binding.btnToggleFlashlight.imageTintList = ColorStateList.valueOf(Color.WHITE)
            binding.btnToggleFlashlight.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.overlay_panel))
        }
    }

    override fun onResume() {
        super.onResume()
        if (::locationTracker.isInitialized && locationTracker.hasPermission()) {
            startLocationTracking()
        }
    }

    override fun onPause() {
        super.onPause()
        if (::locationTracker.isInitialized) {
            locationTracker.stopTracking()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopCamera()
        if (::locationTracker.isInitialized) {
            locationTracker.stopTracking()
        }
        cameraExecutor?.shutdown()
        detector?.close()
    }
}
