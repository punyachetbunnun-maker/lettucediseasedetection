package com.lettuceguard.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

class LettuceDetector(
    private val context: Context,
    val currentModel: ModelItem? = null,
    var confidenceThreshold: Float = DEFAULT_CONFIDENCE,
    var iouThreshold: Float = 0.45f
) {

    companion object {
        const val DEFAULT_CONFIDENCE = 0.35f

        /**
         * Only these classes are ever shown to the user. Every other class the model knows
         * (Downy_mildew in the original model, other_disease in retrained models) is a hidden
         * "reject" class: the model still recognises it, but the app reports nothing for it.
         * Keeping it as a class stops the model from forcing a diseased leaf into
         * "healthy" or "Powdery_mildew".
         */
        val REPORTED_LABELS = setOf("Powdery_mildew", "healthy")

        /** A box must contain at least this share of leaf-coloured pixels to count as lettuce. */
        const val MIN_LEAF_COLOR_RATIO = 0.25f

        /** Boxes smaller than this share of the image are ignored (specks, far-away objects). */
        const val MIN_BOX_AREA = 0.01f
    }

    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    var isGpuAccelerated: Boolean = false
        private set

    // Class order trained in the ultralytics model. Index 0 is the hidden reject class:
    // "Downy_mildew" in the original model, "other_disease" in retrained models
    // (training/data.yaml keeps the same order so both models plug in the same way).
    val labels = listOf("Downy_mildew", "Powdery_mildew", "healthy")

    private fun isReported(classId: Int): Boolean = labels[classId] in REPORTED_LABELS

    private val inputSize = 640
    private var isNCHW = true
    private var isTransposedOutput = true // [1, 7, 8400] vs [1, 8400, 7]
    private var numAnchors = 8400
    private var numAttributes = 7

    val activeModelName: String
        get() = currentModel?.displayName ?: "Default YOLOv8s (Bundled)"

    init {
        setupInterpreter()
    }

    private fun setupInterpreter() {
        try {
            val modelBuffer = loadActiveModelBuffer()
            val options = Interpreter.Options().apply {
                setNumThreads(4)
                try {
                    val delegate = GpuDelegate()
                    gpuDelegate = delegate
                    addDelegate(delegate)
                    isGpuAccelerated = true
                } catch (t: Throwable) {
                    isGpuAccelerated = false
                    // GPU delegate not available on this device, CPU multi-threading will be used
                }
            }

            val interp = Interpreter(modelBuffer, options)
            inspectTensors(interp)
            interpreter = interp
        } catch (e: Exception) {
            e.printStackTrace()
            isGpuAccelerated = false
            // Fallback purely on CPU threads
            try {
                val modelBuffer = loadActiveModelBuffer()
                val options = Interpreter.Options().apply {
                    setNumThreads(4)
                }
                val interp = Interpreter(modelBuffer, options)
                inspectTensors(interp)
                interpreter = interp
            } catch (fallbackEx: Exception) {
                fallbackEx.printStackTrace()
            }
        }
    }

    private fun inspectTensors(interp: Interpreter) {
        val inputTensor = interp.getInputTensor(0)
        val inShape = inputTensor.shape() // [1, 3, 640, 640] or [1, 640, 640, 3]
        if (inShape.size == 4) {
            isNCHW = inShape[1] == 3
        }

        val outputTensor = interp.getOutputTensor(0)
        val outShape = outputTensor.shape() // [1, 7, 8400] or [1, 8400, 7]
        if (outShape.size == 3) {
            if (outShape[1] == 7 || outShape[1] < outShape[2]) {
                isTransposedOutput = true
                numAttributes = outShape[1]
                numAnchors = outShape[2]
            } else {
                isTransposedOutput = false
                numAnchors = outShape[1]
                numAttributes = outShape[2]
            }
        }
    }

    private fun loadActiveModelBuffer(): ByteBuffer {
        val model = currentModel
        return if (model == null || model.isAsset) {
            val assetName = model?.fileName ?: "lettuce_disease.tflite"
            val fileDescriptor = context.assets.openFd(assetName)
            val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
            val fileChannel = inputStream.channel
            val startOffset = fileDescriptor.startOffset
            val declaredLength = fileDescriptor.declaredLength
            fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
        } else {
            val file = File(model.filePath ?: "")
            if (!file.exists()) {
                // Fallback to bundled asset
                val fileDescriptor = context.assets.openFd("lettuce_disease.tflite")
                val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
                val fileChannel = inputStream.channel
                fileChannel.map(FileChannel.MapMode.READ_ONLY, fileDescriptor.startOffset, fileDescriptor.declaredLength)
            } else {
                val inputStream = FileInputStream(file)
                val fileChannel = inputStream.channel
                fileChannel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
            }
        }
    }

    /**
     * Runs disease detection on the provided bitmap.
     * Returns a list of DetectionResult with normalized coordinates [0..1].
     */
    fun detect(bitmap: Bitmap): List<DetectionResult> {
        val interp = interpreter ?: return emptyList()

        val originalWidth = bitmap.width.toFloat()
        val originalHeight = bitmap.height.toFloat()

        // 1. Aspect-ratio preserving letterbox preprocessing
        val scale = min(inputSize / originalWidth, inputSize / originalHeight)
        val scaledW = (originalWidth * scale).toInt()
        val scaledH = (originalHeight * scale).toInt()
        val padX = (inputSize - scaledW) / 2f
        val padY = (inputSize - scaledH) / 2f

        val letterboxBitmap = Bitmap.createBitmap(inputSize, inputSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(letterboxBitmap)
        canvas.drawColor(Color.rgb(114, 114, 114)) // YOLO gray background

        val matrix = Matrix().apply {
            postScale(scale, scale)
            postTranslate(padX, padY)
        }
        canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))

        // 2. Prepare input tensor byte buffer
        val inputBuffer = ByteBuffer.allocateDirect(1 * 3 * inputSize * inputSize * 4).apply {
            order(ByteOrder.nativeOrder())
            rewind()
        }

        val numPixels = inputSize * inputSize
        val pixels = IntArray(numPixels)
        letterboxBitmap.getPixels(pixels, 0, inputSize, 0, 0, inputSize, inputSize)

        if (isNCHW) {
            // Channel-first [1, 3, 640, 640]
            val rChannel = FloatArray(numPixels)
            val gChannel = FloatArray(numPixels)
            val bChannel = FloatArray(numPixels)

            for (i in 0 until numPixels) {
                val pixel = pixels[i]
                rChannel[i] = ((pixel shr 16) and 0xFF) / 255.0f
                gChannel[i] = ((pixel shr 8) and 0xFF) / 255.0f
                bChannel[i] = (pixel and 0xFF) / 255.0f
            }

            for (i in 0 until numPixels) inputBuffer.putFloat(rChannel[i])
            for (i in 0 until numPixels) inputBuffer.putFloat(gChannel[i])
            for (i in 0 until numPixels) inputBuffer.putFloat(bChannel[i])
        } else {
            // Channel-last [1, 640, 640, 3]
            for (pixel in pixels) {
                val r = ((pixel shr 16) and 0xFF) / 255.0f
                val g = ((pixel shr 8) and 0xFF) / 255.0f
                val b = (pixel and 0xFF) / 255.0f
                inputBuffer.putFloat(r)
                inputBuffer.putFloat(g)
                inputBuffer.putFloat(b)
            }
        }

        // 3. Run Inference
        val outputBuffer: Any = if (isTransposedOutput) {
            Array(1) { Array(numAttributes) { FloatArray(numAnchors) } }
        } else {
            Array(1) { Array(numAnchors) { FloatArray(numAttributes) } }
        }

        interp.run(inputBuffer, outputBuffer)

        // 4. Parse Candidates
        val candidates = mutableListOf<CandidateDetection>()

        for (i in 0 until numAnchors) {
            val cx: Float
            val cy: Float
            val w: Float
            val h: Float
            var maxClassScore = 0f
            var maxClassId = -1

            if (isTransposedOutput) {
                @Suppress("UNCHECKED_CAST")
                val out = outputBuffer as Array<Array<FloatArray>>
                cx = out[0][0][i]
                cy = out[0][1][i]
                w = out[0][2][i]
                h = out[0][3][i]

                for (c in 0 until (numAttributes - 4)) {
                    val score = out[0][4 + c][i]
                    if (score > maxClassScore) {
                        maxClassScore = score
                        maxClassId = c
                    }
                }
            } else {
                @Suppress("UNCHECKED_CAST")
                val out = outputBuffer as Array<Array<FloatArray>>
                cx = out[0][i][0]
                cy = out[0][i][1]
                w = out[0][i][2]
                h = out[0][i][3]

                for (c in 0 until (numAttributes - 4)) {
                    val score = out[0][i][4 + c]
                    if (score > maxClassScore) {
                        maxClassScore = score
                        maxClassId = c
                    }
                }
            }

            if (maxClassScore >= confidenceThreshold && maxClassId in labels.indices) {
                // Check if LiteRT exported normalized [0..1] or pixel coordinates [0..640]
                val isNormalizedCoord = cx <= 1.01f && cy <= 1.01f && w <= 1.01f && h <= 1.01f
                val pixelCx = if (isNormalizedCoord) cx * inputSize else cx
                val pixelCy = if (isNormalizedCoord) cy * inputSize else cy
                val pixelW = if (isNormalizedCoord) w * inputSize else w
                val pixelH = if (isNormalizedCoord) h * inputSize else h

                // Map from letterboxed space to original image space
                val x0 = (pixelCx - pixelW / 2f - padX) / scale
                val y0 = (pixelCy - pixelH / 2f - padY) / scale
                val x1 = (pixelCx + pixelW / 2f - padX) / scale
                val y1 = (pixelCy + pixelH / 2f - padY) / scale

                // Clamp to normalized [0f..1f]
                val normLeft = max(0f, min(1f, x0 / originalWidth))
                val normTop = max(0f, min(1f, y0 / originalHeight))
                val normRight = max(0f, min(1f, x1 / originalWidth))
                val normBottom = max(0f, min(1f, y1 / originalHeight))

                if (normRight > normLeft && normBottom > normTop) {
                    val rect = RectF(normLeft, normTop, normRight, normBottom)
                    candidates.add(
                        CandidateDetection(
                            rect = rect,
                            classId = maxClassId,
                            score = maxClassScore
                        )
                    )
                }
            }
        }

        // 5. Apply class-agnostic Non-Maximum Suppression (NMS).
        // Hidden-class boxes take part, so a leaf the model sees as another disease
        // suppresses weaker Powdery/healthy boxes on that same leaf instead of letting them through.
        val nmsResults = applyNMS(candidates, iouThreshold)

        // 6. Drop hidden classes, tiny boxes, and boxes that are not leaf-coloured (non-lettuce objects)
        val accepted = nmsResults.filter { det ->
            isReported(det.classId) &&
                det.rect.width() * det.rect.height() >= MIN_BOX_AREA &&
                leafColorRatio(bitmap, det.rect) >= MIN_LEAF_COLOR_RATIO
        }

        // 7. Map to DetectionResult with specific color coding
        return accepted.map { det ->
            val label = labels[det.classId]
            val color = when (label.lowercase().replace("_", " ")) {
                "powdery mildew" -> Color.parseColor("#FFA000") // Amber
                "healthy" -> Color.parseColor("#00E676") // Green
                else -> Color.parseColor("#66BB6A")
            }
            DetectionResult(
                boundingBox = det.rect,
                label = label,
                confidence = det.score,
                color = color
            )
        }
    }

    private data class CandidateDetection(
        val rect: RectF,
        val classId: Int,
        val score: Float
    )

    private fun applyNMS(candidates: List<CandidateDetection>, iouThresh: Float): List<CandidateDetection> {
        val sorted = candidates.sortedByDescending { it.score }
        val selected = mutableListOf<CandidateDetection>()

        for (candidate in sorted) {
            var shouldKeep = true
            for (accepted in selected) {
                if (calculateIoU(candidate.rect, accepted.rect) > iouThresh) {
                    shouldKeep = false
                    break
                }
            }
            if (shouldKeep) {
                selected.add(candidate)
            }
        }
        return selected
    }

    /**
     * Share of sampled pixels inside [normRect] (normalized 0..1) that look like lettuce leaf:
     * green to yellow-green hues with some saturation. Powdery leaves still pass because the
     * green leaf shows between the white patches; fences, cars, soil and skin mostly do not.
     */
    private fun leafColorRatio(bitmap: Bitmap, normRect: RectF): Float {
        val left = (normRect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (normRect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = (normRect.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (normRect.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height)

        // Sample on a grid of at most ~40x40 points to keep this cheap on every camera frame
        val stepX = max(1, (right - left) / 40)
        val stepY = max(1, (bottom - top) / 40)
        val hsv = FloatArray(3)
        var total = 0
        var leafLike = 0

        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                Color.colorToHSV(bitmap.getPixel(x, y), hsv)
                total++
                // Hue 50°-170° = yellow-green through green; ignore greys/whites/near-black pixels
                if (hsv[0] in 50f..170f && hsv[1] >= 0.15f && hsv[2] >= 0.12f) {
                    leafLike++
                }
                x += stepX
            }
            y += stepY
        }
        return if (total > 0) leafLike.toFloat() / total else 0f
    }

    private fun calculateIoU(a: RectF, b: RectF): Float {
        val intersectionLeft = max(a.left, b.left)
        val intersectionTop = max(a.top, b.top)
        val intersectionRight = min(a.right, b.right)
        val intersectionBottom = min(a.bottom, b.bottom)

        val intersectionArea = max(0f, intersectionRight - intersectionLeft) *
                max(0f, intersectionBottom - intersectionTop)

        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)

        val unionArea = areaA + areaB - intersectionArea
        return if (unionArea > 0) intersectionArea / unionArea else 0f
    }

    fun close() {
        interpreter?.close()
        interpreter = null
        gpuDelegate?.close()
        gpuDelegate = null
    }
}
