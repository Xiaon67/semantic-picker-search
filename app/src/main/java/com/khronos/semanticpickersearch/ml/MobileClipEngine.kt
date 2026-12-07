package com.khronos.semanticpickersearch.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MobileClipEngine(context: Context) {

    private val appContext = context.applicationContext
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val tokenizer by lazy { ClipTokenizer(appContext) }

    private var visionSession: OrtSession? = null
    private var textSession: OrtSession? = null
    private val visionLock = Any()
    private val textLock = Any()

    private fun getOrCreateVisionSession(): OrtSession {
        visionSession?.let { return it }
        synchronized(visionLock) {
            visionSession?.let { return it }
            val modelFile = ensureAssetFile("mobileclip/vision_model.onnx")
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(2)
            }
            return env.createSession(modelFile.absolutePath, opts).also { visionSession = it }
        }
    }

    private fun getOrCreateTextSession(): OrtSession {
        textSession?.let { return it }
        synchronized(textLock) {
            textSession?.let { return it }
            val modelFile = ensureAssetFile("mobileclip/text_model_fp16.onnx")
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setIntraOpNumThreads(4)
            }
            return env.createSession(modelFile.absolutePath, opts).also { textSession = it }
        }
    }

    fun encodeImage(bitmap: Bitmap): FloatArray {
        val session = getOrCreateVisionSession()
        val inputBuffer = preprocessImage(bitmap)
        val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())

        OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
            session.run(mapOf("pixel_values" to tensor)).use { result ->
                val raw = extractVector(result[0].value)
                return l2Normalize(raw)
            }
        }
    }

    fun encodeText(query: String): FloatArray {
        val session = getOrCreateTextSession()
        val ids = tokenizer.tokenize(query)
        val buffer = LongBuffer.wrap(ids)
        val shape = longArrayOf(1, ClipTokenizer.MAX_LENGTH.toLong())

        OnnxTensor.createTensor(env, buffer, shape).use { tensor ->
            session.run(mapOf("input_ids" to tensor)).use { result ->
                val raw = extractVector(result[0].value)
                return l2Normalize(raw)
            }
        }
    }

    private fun preprocessImage(src: Bitmap): FloatBuffer {
        // Match Xenova/mobileclip_s0 preprocessor_config.json:
        // shortest_edge=256, center_crop=256x256, rescale=1/255, do_normalize=false
        val w = src.width
        val h = src.height
        val scale = INPUT_SIZE.toFloat() / minOf(w, h).toFloat()
        val scaledW = maxOf(INPUT_SIZE, (w * scale).roundToInt())
        val scaledH = maxOf(INPUT_SIZE, (h * scale).roundToInt())

        val cropped = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(cropped)
        canvas.drawColor(Color.BLACK)

        val left = (scaledW - INPUT_SIZE) / 2
        val top = (scaledH - INPUT_SIZE) / 2
        val srcLeft = (left / scale).roundToInt().coerceIn(0, maxOf(0, w - 1))
        val srcTop = (top / scale).roundToInt().coerceIn(0, maxOf(0, h - 1))
        val srcRight = ((left + INPUT_SIZE) / scale).roundToInt().coerceIn(srcLeft + 1, w)
        val srcBottom = ((top + INPUT_SIZE) / scale).roundToInt().coerceIn(srcTop + 1, h)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(
            src,
            Rect(srcLeft, srcTop, srcRight, srcBottom),
            Rect(0, 0, INPUT_SIZE, INPUT_SIZE),
            paint
        )

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        cropped.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        cropped.recycle()

        val planeSize = INPUT_SIZE * INPUT_SIZE
        val byteBuf = ByteBuffer.allocateDirect(3 * planeSize * 4).order(ByteOrder.nativeOrder())
        val floatBuf = byteBuf.asFloatBuffer()

        val inv255 = 1.0f / 255.0f
        for (i in 0 until planeSize) {
            val px = pixels[i]
            floatBuf.put(i, ((px ushr 16) and 0xFF) * inv255)
            floatBuf.put(planeSize + i, ((px ushr 8) and 0xFF) * inv255)
            floatBuf.put(2 * planeSize + i, (px and 0xFF) * inv255)
        }
        floatBuf.rewind()
        return floatBuf
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractVector(value: Any): FloatArray {
        return when (value) {
            is Array<*> -> (value[0] as FloatArray).copyOf()
            is FloatArray -> value.copyOf()
            else -> throw IllegalStateException("Unexpected ONNX output type: ${value::class.java}")
        }
    }

    private fun ensureAssetFile(assetPath: String): File {
        val outDir = File(appContext.filesDir, "mobileclip_models")
        if (!outDir.exists()) outDir.mkdirs()
        val outFile = File(outDir, File(assetPath).name)
        if (!outFile.exists() || outFile.length() == 0L) {
            val tmp = File(outDir, "${outFile.name}.tmp")
            appContext.assets.open(assetPath).use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (outFile.exists()) outFile.delete()
            tmp.renameTo(outFile)
        }
        return outFile
    }

    fun close() {
        synchronized(visionLock) {
            visionSession?.close()
            visionSession = null
        }
        synchronized(textLock) {
            textSession?.close()
            textSession = null
        }
    }

    companion object {
        const val INPUT_SIZE = 256
        const val EMBED_DIM = 512

        fun l2Normalize(vec: FloatArray): FloatArray {
            var sum = 0.0
            for (v in vec) {
                require(v.isFinite()) { "Non-finite value in MobileCLIP output vector" }
                sum += (v * v).toDouble()
            }
            val norm = sqrt(sum).toFloat()
            require(norm > 1e-12f) { "Zero-norm output vector from MobileCLIP" }
            val out = FloatArray(vec.size)
            for (i in vec.indices) out[i] = vec[i] / norm
            return out
        }

        fun quantizeToInt8(normalized: FloatArray): ByteArray {
            val out = ByteArray(normalized.size)
            for (i in normalized.indices) {
                val v = if (normalized[i].isFinite()) normalized[i] else 0f
                val q = (v * 127.0f).roundToInt().coerceIn(-127, 127)
                out[i] = q.toByte()
            }
            return out
        }
    }
}
