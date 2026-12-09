package com.lettuceguard.app

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel

class ModelManager(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("lettuce_model_prefs", Context.MODE_PRIVATE)

    private val modelsDir: File = File(context.filesDir, "models").apply {
        if (!exists()) mkdirs()
    }

    private val metaFile: File = File(context.filesDir, "custom_models_meta.json")

    companion object {
        const val DEFAULT_MODEL_ID = "default_yolov8s"
        const val DEFAULT_MODEL_ASSET = "lettuce_disease.tflite"
        private const val KEY_ACTIVE_MODEL_ID = "active_model_id"
    }

    fun getDefaultModel(): ModelItem {
        var sizeBytes = 44747204L
        try {
            val fd = context.assets.openFd(DEFAULT_MODEL_ASSET)
            sizeBytes = fd.length
            fd.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return ModelItem(
            id = DEFAULT_MODEL_ID,
            displayName = "Default YOLOv8s (Bundled)",
            fileName = DEFAULT_MODEL_ASSET,
            filePath = null,
            isAsset = true,
            sizeBytes = sizeBytes,
            inputShape = "[1, 3, 640, 640]",
            outputShape = "[1, 7, 8400]",
            numClasses = 3
        )
    }

    fun getAllModels(): List<ModelItem> {
        val list = mutableListOf<ModelItem>()
        list.add(getDefaultModel())

        val customModels = loadCustomModelsMeta()
        // Validate that custom model files actually exist on disk
        val existingCustom = customModels.filter { item ->
            item.filePath != null && File(item.filePath).exists()
        }

        if (existingCustom.size != customModels.size) {
            saveCustomModelsMeta(existingCustom)
        }

        list.addAll(existingCustom)
        return list
    }

    fun getActiveModelId(): String {
        val activeId = prefs.getString(KEY_ACTIVE_MODEL_ID, DEFAULT_MODEL_ID) ?: DEFAULT_MODEL_ID
        // Ensure active model actually exists
        val all = getAllModels()
        if (all.none { it.id == activeId }) {
            setActiveModelId(DEFAULT_MODEL_ID)
            return DEFAULT_MODEL_ID
        }
        return activeId
    }

    fun getActiveModel(): ModelItem {
        val activeId = getActiveModelId()
        return getAllModels().find { it.id == activeId } ?: getDefaultModel()
    }

    fun setActiveModelId(id: String): Boolean {
        val all = getAllModels()
        val exists = all.any { it.id == id }
        if (exists) {
            prefs.edit().putString(KEY_ACTIVE_MODEL_ID, id).apply()
            return true
        }
        return false
    }

    /**
     * Imports a .tflite model file from an external URI, validates it via TFLite Interpreter,
     * inspects tensor shapes, and registers it in the local model directory.
     */
    fun importModel(uri: Uri, originalFileName: String): Result<ModelItem> {
        return try {
            val sanitizedName = originalFileName.replace("[^a-zA-Z0-9._-]".toRegex(), "_")
            val baseName = if (sanitizedName.endsWith(".tflite", ignoreCase = true)) {
                sanitizedName.substring(0, sanitizedName.length - 7)
            } else {
                sanitizedName
            }
            val targetFileName = "${baseName}_${System.currentTimeMillis()}.tflite"
            val targetFile = File(modelsDir, targetFileName)

            // 1. Copy bytes to target file
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                }
            } ?: return Result.failure(Exception("Cannot open selected file stream"))

            if (!targetFile.exists() || targetFile.length() == 0L) {
                targetFile.delete()
                return Result.failure(Exception("Imported file is empty"))
            }

            // 2. Validate with TFLite Interpreter & inspect tensors
            val (inputShapeStr, outputShapeStr, numClasses) = validateAndInspectModel(targetFile)

            val modelId = "custom_${System.currentTimeMillis()}"
            val modelItem = ModelItem(
                id = modelId,
                displayName = originalFileName,
                fileName = targetFileName,
                filePath = targetFile.absolutePath,
                isAsset = false,
                sizeBytes = targetFile.length(),
                inputShape = inputShapeStr,
                outputShape = outputShapeStr,
                numClasses = numClasses,
                addedTimestamp = System.currentTimeMillis()
            )

            // 3. Save to metadata
            val currentList = loadCustomModelsMeta().toMutableList()
            currentList.add(modelItem)
            saveCustomModelsMeta(currentList)

            Result.success(modelItem)
        } catch (e: Exception) {
            e.printStackTrace()
            Result.failure(e)
        }
    }

    fun deleteModel(id: String): Boolean {
        if (id == DEFAULT_MODEL_ID) return false

        val currentList = loadCustomModelsMeta().toMutableList()
        val itemToDelete = currentList.find { it.id == id } ?: return false

        // Remove from file system
        itemToDelete.filePath?.let { path ->
            val file = File(path)
            if (file.exists()) file.delete()
        }

        currentList.remove(itemToDelete)
        saveCustomModelsMeta(currentList)

        // If the active model was deleted, revert back to default
        if (getActiveModelId() == id) {
            setActiveModelId(DEFAULT_MODEL_ID)
        }

        return true
    }

    private fun validateAndInspectModel(file: File): Triple<String, String, Int> {
        val inputStream = FileInputStream(file)
        val channel = inputStream.channel
        val buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())

        val options = Interpreter.Options().apply { setNumThreads(2) }
        val testInterp = Interpreter(buffer, options)

        try {
            val inputTensor = testInterp.getInputTensor(0)
            val inShape = inputTensor.shape()
            val inputShapeStr = inShape.contentToString()

            val outputTensor = testInterp.getOutputTensor(0)
            val outShape = outputTensor.shape()
            val outputShapeStr = outShape.contentToString()

            var numClasses = 3
            if (outShape.size == 3) {
                val dim1 = outShape[1]
                val dim2 = outShape[2]
                val numAttr = if (dim1 < dim2) dim1 else dim2
                // In YOLO (cx, cy, w, h + classes), numClasses = numAttr - 4
                if (numAttr > 4) {
                    numClasses = numAttr - 4
                }
            }

            return Triple(inputShapeStr, outputShapeStr, numClasses)
        } finally {
            testInterp.close()
            channel.close()
            inputStream.close()
        }
    }

    private fun loadCustomModelsMeta(): List<ModelItem> {
        if (!metaFile.exists()) return emptyList()

        return try {
            val jsonStr = metaFile.readText()
            val jsonArray = JSONArray(jsonStr)
            val list = mutableListOf<ModelItem>()

            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                list.add(
                    ModelItem(
                        id = obj.getString("id"),
                        displayName = obj.getString("displayName"),
                        fileName = obj.getString("fileName"),
                        filePath = obj.getString("filePath"),
                        isAsset = false,
                        sizeBytes = obj.getLong("sizeBytes"),
                        inputShape = obj.getString("inputShape"),
                        outputShape = obj.getString("outputShape"),
                        numClasses = obj.optInt("numClasses", 3),
                        addedTimestamp = obj.optLong("addedTimestamp", System.currentTimeMillis())
                    )
                )
            }
            list
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    private fun saveCustomModelsMeta(models: List<ModelItem>) {
        try {
            val jsonArray = JSONArray()
            for (item in models) {
                val obj = JSONObject().apply {
                    put("id", item.id)
                    put("displayName", item.displayName)
                    put("fileName", item.fileName)
                    put("filePath", item.filePath)
                    put("sizeBytes", item.sizeBytes)
                    put("inputShape", item.inputShape)
                    put("outputShape", item.outputShape)
                    put("numClasses", item.numClasses)
                    put("addedTimestamp", item.addedTimestamp)
                }
                jsonArray.put(obj)
            }
            metaFile.writeText(jsonArray.toString(2))
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
