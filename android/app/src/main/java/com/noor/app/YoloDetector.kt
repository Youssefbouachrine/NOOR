package com.noor.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Real-time YOLOv8n object detector using ONNX Runtime (`yolov8n.onnx` in assets).
 */
class YoloDetector(private val context: Context) : Closeable {

    enum class Direction { LEFT, AHEAD, RIGHT }
    enum class Proximity { FAR, NEAR, VERY_CLOSE }

    data class Detection(
        val classId: Int,
        val confidence: Float,
        val direction: Direction,
        val proximity: Proximity,
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float
    )

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String = "images"
    private var inputWidth: Int = 320
    private var inputHeight: Int = 320

    val isLoaded: Boolean
        get() = session != null

    @Synchronized
    fun loadFromAssets(assetName: String = ASSET_NAME): Result<String> {
        if (session != null) {
            return Result.success("YOLOv8n ready (${inputWidth}x${inputHeight})")
        }
        return try {
            val modelBytes = context.assets.open(assetName).use { it.readBytes() }
            val ortEnv = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply {
                val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
                setIntraOpNumThreads(threads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            val ortSession = ortEnv.createSession(modelBytes, opts)

            val firstInput = ortSession.inputInfo.entries.firstOrNull()
            if (firstInput != null) {
                inputName = firstInput.key
                val shape = (firstInput.value.info as? TensorInfo)?.shape
                if (shape != null && shape.size == 4) {
                    val h = shape[2].toInt()
                    val w = shape[3].toInt()
                    if (h > 0 && w > 0) {
                        inputHeight = h
                        inputWidth = w
                    }
                }
            }

            env = ortEnv
            session = ortSession
            Result.success("YOLOv8n ready (${inputWidth}x${inputHeight})")
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    "Missing assets/$assetName — run android/export-yolo.ps1 (${e.message})"
                )
            )
        }
    }

    @Synchronized
    fun detectJpeg(
        jpegBytes: ByteArray,
        confThreshold: Float = 0.45f,
        iouThreshold: Float = 0.45f
    ): List<Detection> {
        val ortEnv = env ?: return emptyList()
        val ortSession = session ?: return emptyList()

        val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return emptyList()
        val letterboxed = letterbox(bitmap, inputWidth, inputHeight)
        if (letterboxed !== bitmap) {
            bitmap.recycle()
        }

        val floatBuf = bitmapToNchwFloatBuffer(letterboxed, inputWidth, inputHeight)
        letterboxed.recycle()

        val shape = longArrayOf(1L, 3L, inputHeight.toLong(), inputWidth.toLong())
        return OnnxTensor.createTensor(ortEnv, floatBuf, shape).use { inputTensor ->
            ortSession.run(mapOf(inputName to inputTensor)).use { outputs ->
                val outTensor = outputs[0] as? OnnxTensor ?: return emptyList()
                parseYoloOutput(outTensor, confThreshold, iouThreshold)
            }
        }
    }

    private fun letterbox(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        if (src.width == targetW && src.height == targetH) return src
        val scale = min(targetW.toFloat() / src.width, targetH.toFloat() / src.height)
        val newW = (src.width * scale).toInt().coerceAtLeast(1)
        val newH = (src.height * scale).toInt().coerceAtLeast(1)

        val resized = Bitmap.createScaledBitmap(src, newW, newH, true)
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.rgb(114, 114, 114))
        val left = (targetW - newW) / 2f
        val top = (targetH - newH) / 2f
        canvas.drawBitmap(resized, left, top, null)
        if (resized !== src) resized.recycle()
        return out
    }

    private fun bitmapToNchwFloatBuffer(bitmap: Bitmap, w: Int, h: Int): FloatBuffer {
        val pixelCount = w * h
        val pixels = IntArray(pixelCount)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val buf = FloatBuffer.allocate(3 * pixelCount)
        val gOffset = pixelCount
        val bOffset = 2 * pixelCount
        for (i in 0 until pixelCount) {
            val p = pixels[i]
            buf.put(i, ((p shr 16) and 0xFF) / 255.0f)
            buf.put(gOffset + i, ((p shr 8) and 0xFF) / 255.0f)
            buf.put(bOffset + i, (p and 0xFF) / 255.0f)
        }
        buf.rewind()
        return buf
    }

    private fun parseYoloOutput(
        tensor: OnnxTensor,
        confThreshold: Float,
        iouThreshold: Float
    ): List<Detection> {
        val shape = tensor.info.shape
        if (shape.size != 3) return emptyList()

        val dim1 = shape[1].toInt()
        val dim2 = shape[2].toInt()
        val channelsFirst = dim1 < dim2 // [1, 84, N] vs [1, N, 84]
        val numChannels = if (channelsFirst) dim1 else dim2
        val numAnchors = if (channelsFirst) dim2 else dim1
        val numClasses = numChannels - 4
        if (numClasses <= 0 || numAnchors <= 0) return emptyList()

        val fb = tensor.floatBuffer
        val candidates = ArrayList<Detection>()

        for (i in 0 until numAnchors) {
            var bestClass = -1
            var bestScore = confThreshold

            for (c in 0 until numClasses) {
                val idx = if (channelsFirst) (4 + c) * numAnchors + i else i * numChannels + (4 + c)
                val score = fb.get(idx)
                if (score > bestScore) {
                    bestScore = score
                    bestClass = c
                }
            }
            if (bestClass < 0) continue

            val cx = fb.get(if (channelsFirst) i else i * numChannels)
            val cy = fb.get(if (channelsFirst) numAnchors + i else i * numChannels + 1)
            val bw = fb.get(if (channelsFirst) 2 * numAnchors + i else i * numChannels + 2)
            val bh = fb.get(if (channelsFirst) 3 * numAnchors + i else i * numChannels + 3)

            val x1 = (cx - bw / 2f).coerceIn(0f, inputWidth.toFloat())
            val y1 = (cy - bh / 2f).coerceIn(0f, inputHeight.toFloat())
            val x2 = (cx + bw / 2f).coerceIn(0f, inputWidth.toFloat())
            val y2 = (cy + bh / 2f).coerceIn(0f, inputHeight.toFloat())

            val normCx = cx / inputWidth.toFloat()
            val direction = when {
                normCx < 0.35f -> Direction.LEFT
                normCx > 0.65f -> Direction.RIGHT
                else -> Direction.AHEAD
            }

            val heightRatio = bh / inputHeight.toFloat()
            val proximity = when {
                heightRatio >= 0.55f -> Proximity.VERY_CLOSE
                heightRatio >= 0.25f -> Proximity.NEAR
                else -> Proximity.FAR
            }

            candidates += Detection(
                classId = bestClass,
                confidence = bestScore,
                direction = direction,
                proximity = proximity,
                x1 = x1,
                y1 = y1,
                x2 = x2,
                y2 = y2
            )
        }

        val kept = nms(candidates, iouThreshold)
        return kept.sortedWith(
            compareByDescending<Detection> { it.proximity.ordinal }
                .thenByDescending { it.confidence }
        )
    }

    private fun nms(boxes: List<Detection>, iouThreshold: Float): List<Detection> {
        val sorted = boxes.sortedByDescending { it.confidence }
        val selected = ArrayList<Detection>()
        for (cand in sorted) {
            val overlaps = selected.any {
                it.classId == cand.classId && iou(it, cand) > iouThreshold
            }
            if (!overlaps) {
                selected += cand
            }
        }
        return selected
    }

    private fun iou(a: Detection, b: Detection): Float {
        val ix1 = max(a.x1, b.x1)
        val iy1 = max(a.y1, b.y1)
        val ix2 = min(a.x2, b.x2)
        val iy2 = min(a.y2, b.y2)
        val iw = max(0f, ix2 - ix1)
        val ih = max(0f, iy2 - iy1)
        val inter = iw * ih
        if (inter <= 0f) return 0f
        val areaA = (a.x2 - a.x1) * (a.y2 - a.y1)
        val areaB = (b.x2 - b.x1) * (b.y2 - b.y1)
        return inter / (areaA + areaB - inter).coerceAtLeast(1e-6f)
    }

    @Synchronized
    override fun close() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        env = null
    }

    companion object {
        const val ASSET_NAME = "yolov8n.onnx"
    }
}
