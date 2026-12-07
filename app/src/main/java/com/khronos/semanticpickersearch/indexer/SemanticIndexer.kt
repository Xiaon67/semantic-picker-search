package com.khronos.semanticpickersearch.indexer

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.khronos.semanticpickersearch.data.IndexStats
import com.khronos.semanticpickersearch.data.IndexedMedia
import com.khronos.semanticpickersearch.data.IndexedRecordWrite
import com.khronos.semanticpickersearch.data.SemanticSearchDatabase
import com.khronos.semanticpickersearch.ml.MobileClipEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

data class SemanticIndexingUiState(
    val isRunning: Boolean = false,
    val processed: Int = 0,
    val totalToProcess: Int = 0,
    val totalDeviceImages: Int = 0,
    val itemsPerSecond: Float = 0f,
    val currentFileName: String = "",
    val lastError: String? = null,
    val stats: IndexStats = IndexStats()
) {
    val progressFraction: Float
        get() = if (totalToProcess > 0) (processed.toFloat() / totalToProcess).coerceIn(0f, 1f) else 0f

    val estimatedSecondsRemaining: Long?
        get() {
            val remaining = totalToProcess - processed
            if (!isRunning || remaining <= 0 || itemsPerSecond < 0.1f) return null
            return (remaining / itemsPerSecond).toLong()
        }
}

object SemanticIndexingStateHolder {
    private val _state = MutableStateFlow(SemanticIndexingUiState())
    val state: StateFlow<SemanticIndexingUiState> = _state.asStateFlow()

    fun refreshStats(db: SemanticSearchDatabase) {
        val stats = db.getStats()
        _state.update { it.copy(stats = stats) }
    }

    fun update(transform: (SemanticIndexingUiState) -> SemanticIndexingUiState) {
        _state.update(transform)
    }
}

class SemanticIndexer(
    private val context: Context,
    private val database: SemanticSearchDatabase,
    private val clipEngine: MobileClipEngine
) {
    private data class DeviceImage(
        val id: Long,
        val dateModified: Long,
        val dateTaken: Long,
        val displayName: String,
        val bucketName: String,
        val orientation: Int
    )

    private val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun indexAll(
        forceReindex: Boolean = false,
        onProgress: suspend (processed: Int, total: Int, currentName: String) -> Unit
    ): Int {
        val deviceImages = withContext(Dispatchers.IO) { scanDeviceImages() }
        val existingDates = withContext(Dispatchers.IO) {
            if (forceReindex) emptyMap() else database.getIndexedDates()
        }

        val existingIds = deviceImages.map { it.id }.toHashSet()
        val removedIds = existingDates.keys.filter { it !in existingIds }
        if (removedIds.isNotEmpty()) {
            withContext(Dispatchers.IO) { database.deleteByIds(removedIds) }
        }

        val pending = if (forceReindex) {
            deviceImages
        } else {
            deviceImages.filter { img -> existingDates[img.id] != img.dateModified }
        }

        val baseCompleted = if (forceReindex) 0 else (deviceImages.size - pending.size).coerceAtLeast(0)
        val overallTotal = deviceImages.size

        SemanticIndexingStateHolder.update {
            it.copy(
                isRunning = true,
                processed = baseCompleted,
                totalToProcess = overallTotal,
                totalDeviceImages = deviceImages.size,
                itemsPerSecond = 0f,
                currentFileName = "",
                lastError = null,
                stats = database.getStats()
            )
        }

        if (pending.isEmpty()) {
            SemanticIndexingStateHolder.update {
                it.copy(
                    isRunning = false,
                    processed = overallTotal,
                    totalToProcess = overallTotal,
                    stats = database.getStats()
                )
            }
            return 0
        }

        val startMs = SystemClock.elapsedRealtime()
        val nextIdx = AtomicInteger(0)
        val processedCount = AtomicInteger(0)
        val batchLock = Any()
        val batch = ArrayList<IndexedRecordWrite>(BATCH_SIZE)

        suspend fun flushBatch(forceStats: Boolean) {
            val toWrite: List<IndexedRecordWrite> = synchronized(batchLock) {
                if (batch.isEmpty()) return
                val copy = ArrayList(batch)
                batch.clear()
                copy
            }
            withContext(Dispatchers.IO) {
                database.upsertBatch(toWrite)
            }
            if (forceStats) {
                val stats = withContext(Dispatchers.IO) { database.getStats() }
                SemanticIndexingStateHolder.update { it.copy(stats = stats) }
            }
        }

        try {
            coroutineScope {
                val workerCount = WORKER_CONCURRENCY.coerceAtMost(pending.size)
                repeat(workerCount) {
                    launch(Dispatchers.Default) {
                        while (true) {
                            val idx = nextIdx.getAndIncrement()
                            if (idx >= pending.size) break

                            val img = pending[idx]
                            val record = processSingleImage(img)

                            var shouldFlush = false
                            synchronized(batchLock) {
                                if (record != null) {
                                    batch.add(record)
                                }
                                if (batch.size >= BATCH_SIZE) {
                                    shouldFlush = true
                                }
                            }
                            if (shouldFlush) {
                                flushBatch(forceStats = true)
                            }

                            val done = processedCount.incrementAndGet()
                            if (done % 4 == 0 || done == pending.size) {
                                val elapsedSec = ((SystemClock.elapsedRealtime() - startMs) / 1000f).coerceAtLeast(0.1f)
                                val currentProcessed = processedCount.get()
                                val rate = currentProcessed / elapsedSec
                                val monotonicDone = (baseCompleted + currentProcessed).coerceAtMost(overallTotal)
                                SemanticIndexingStateHolder.update {
                                    it.copy(
                                        processed = maxOf(it.processed, monotonicDone),
                                        itemsPerSecond = rate,
                                        currentFileName = img.displayName
                                    )
                                }
                                onProgress(monotonicDone, overallTotal, img.displayName)
                            }
                        }
                    }
                }
            }

            flushBatch(forceStats = true)
            val finalStats = withContext(Dispatchers.IO) { database.getStats() }
            val totalDone = processedCount.get()
            val finalProcessed = (baseCompleted + totalDone).coerceAtMost(overallTotal)
            SemanticIndexingStateHolder.update {
                it.copy(
                    isRunning = false,
                    processed = maxOf(it.processed, finalProcessed),
                    currentFileName = "",
                    stats = finalStats
                )
            }
            return totalDone
        } catch (ce: CancellationException) {
            val remaining = synchronized(batchLock) {
                val copy = ArrayList(batch)
                batch.clear()
                copy
            }
            if (remaining.isNotEmpty()) {
                database.upsertBatch(remaining)
            }
            SemanticIndexingStateHolder.update {
                it.copy(isRunning = false, stats = database.getStats())
            }
            throw ce
        } catch (t: Throwable) {
            val remaining = synchronized(batchLock) {
                val copy = ArrayList(batch)
                batch.clear()
                copy
            }
            if (remaining.isNotEmpty()) {
                database.upsertBatch(remaining)
            }
            Log.e(TAG, "Semantic indexing failed", t)
            SemanticIndexingStateHolder.update {
                it.copy(
                    isRunning = false,
                    lastError = t.message ?: "Indexing failed",
                    stats = database.getStats()
                )
            }
            throw t
        }
    }

    suspend fun rescanOcrOnly(
        onProgress: suspend (processed: Int, total: Int, currentName: String) -> Unit
    ): Int {
        val deviceImages = withContext(Dispatchers.IO) { scanDeviceImages() }
        val existingStats = withContext(Dispatchers.IO) { database.getStats() }

        SemanticIndexingStateHolder.update {
            it.copy(
                isRunning = true,
                processed = 0,
                totalToProcess = deviceImages.size,
                totalDeviceImages = deviceImages.size,
                itemsPerSecond = 0f,
                currentFileName = "",
                lastError = null,
                stats = existingStats
            )
        }

        if (deviceImages.isEmpty()) {
            SemanticIndexingStateHolder.update {
                it.copy(isRunning = false, stats = database.getStats())
            }
            return 0
        }

        val startMs = SystemClock.elapsedRealtime()
        val nextIdx = AtomicInteger(0)
        val processedCount = AtomicInteger(0)
        val batchLock = Any()
        val batch = ArrayList<IndexedMedia>(BATCH_SIZE)

        suspend fun flushOcrBatch(forceStats: Boolean) {
            val toWrite: List<IndexedMedia> = synchronized(batchLock) {
                if (batch.isEmpty()) return
                val copy = ArrayList(batch)
                batch.clear()
                copy
            }
            withContext(Dispatchers.IO) {
                database.updateOcrBatch(toWrite)
            }
            if (forceStats) {
                val stats = withContext(Dispatchers.IO) { database.getStats() }
                SemanticIndexingStateHolder.update { it.copy(stats = stats) }
            }
        }

        try {
            coroutineScope {
                val workerCount = OCR_WORKER_CONCURRENCY.coerceAtMost(deviceImages.size)
                repeat(workerCount) {
                    launch(Dispatchers.Default) {
                        while (true) {
                            val idx = nextIdx.getAndIncrement()
                            if (idx >= deviceImages.size) break

                            val img = deviceImages[idx]
                            val ocrText = extractOcrOnly(img)
                            val updated = IndexedMedia(
                                mediaId = img.id,
                                dateModified = img.dateModified,
                                dateTaken = img.dateTaken,
                                displayName = img.displayName,
                                bucketName = img.bucketName,
                                ocrText = ocrText,
                                hasEmbedding = true,
                                indexedAt = System.currentTimeMillis()
                            )

                            var shouldFlush = false
                            synchronized(batchLock) {
                                batch.add(updated)
                                if (batch.size >= BATCH_SIZE) shouldFlush = true
                            }
                            if (shouldFlush) flushOcrBatch(forceStats = true)

                            val done = processedCount.incrementAndGet()
                            if (done % 12 == 0 || done == deviceImages.size) {
                                val elapsedSec = ((SystemClock.elapsedRealtime() - startMs) / 1000f).coerceAtLeast(0.1f)
                                val currentProcessed = processedCount.get()
                                val rate = currentProcessed / elapsedSec
                                SemanticIndexingStateHolder.update {
                                    it.copy(
                                        processed = maxOf(it.processed, currentProcessed),
                                        itemsPerSecond = rate,
                                        currentFileName = img.displayName
                                    )
                                }
                                onProgress(currentProcessed, deviceImages.size, img.displayName)
                            }
                        }
                    }
                }
            }

            flushOcrBatch(forceStats = true)
            val finalStats = withContext(Dispatchers.IO) { database.getStats() }
            val totalDone = processedCount.get()
            SemanticIndexingStateHolder.update {
                it.copy(
                    isRunning = false,
                    processed = maxOf(it.processed, totalDone),
                    currentFileName = "",
                    stats = finalStats
                )
            }
            return totalDone
        } catch (ce: CancellationException) {
            val remaining = synchronized(batchLock) {
                val copy = ArrayList(batch)
                batch.clear()
                copy
            }
            if (remaining.isNotEmpty()) database.updateOcrBatch(remaining)
            SemanticIndexingStateHolder.update {
                it.copy(isRunning = false, stats = database.getStats())
            }
            throw ce
        } catch (t: Throwable) {
            val remaining = synchronized(batchLock) {
                val copy = ArrayList(batch)
                batch.clear()
                copy
            }
            if (remaining.isNotEmpty()) database.updateOcrBatch(remaining)
            Log.e(TAG, "OCR rescan failed", t)
            SemanticIndexingStateHolder.update {
                it.copy(
                    isRunning = false,
                    lastError = t.message ?: "OCR scan failed",
                    stats = database.getStats()
                )
            }
            throw t
        }
    }

    private suspend fun extractOcrOnly(img: DeviceImage): String {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, img.id)
        val bitmap = withContext(Dispatchers.IO) { loadUprightBitmap(uri, img.orientation) } ?: return ""
        return try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            textRecognizer.process(inputImage).await().text
                .replace(Regex("\\s+"), " ")
                .trim()
        } catch (e: Exception) {
            Log.w(TAG, "OCR rescan failed for ${img.id}", e)
            ""
        } finally {
            bitmap.recycle()
        }
    }

    fun close() {
        textRecognizer.close()
    }

    private fun scanDeviceImages(): List<DeviceImage> {
        val list = ArrayList<DeviceImage>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.ORIENTATION
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { c ->
            val idIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val modIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val takenIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val nameIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val bucketIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            val orientIdx = c.getColumnIndexOrThrow(MediaStore.Images.Media.ORIENTATION)
            while (c.moveToNext()) {
                list.add(
                    DeviceImage(
                        id = c.getLong(idIdx),
                        dateModified = c.getLong(modIdx),
                        dateTaken = c.getLong(takenIdx),
                        displayName = c.getString(nameIdx) ?: "",
                        bucketName = c.getString(bucketIdx) ?: "",
                        orientation = c.getInt(orientIdx)
                    )
                )
            }
        }
        return list
    }

    private suspend fun processSingleImage(img: DeviceImage): IndexedRecordWrite? {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, img.id)
        val bitmap = withContext(Dispatchers.IO) { loadUprightBitmap(uri, img.orientation) }
            ?: return IndexedRecordWrite(
                media = IndexedMedia(
                    mediaId = img.id,
                    dateModified = img.dateModified,
                    dateTaken = img.dateTaken,
                    displayName = img.displayName,
                    bucketName = img.bucketName,
                    ocrText = "",
                    hasEmbedding = false,
                    indexedAt = System.currentTimeMillis()
                ),
                quantizedEmbedding = null
            )

        return try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val (ocrText, embeddingBytes) = coroutineScope {
                val ocrDeferred = async {
                    try {
                        textRecognizer.process(inputImage).await().text
                            .replace(Regex("\\s+"), " ")
                            .trim()
                    } catch (e: Exception) {
                        Log.w(TAG, "OCR failed for ${img.id}", e)
                        ""
                    }
                }
                val embedDeferred = async(Dispatchers.Default) {
                    try {
                        val vec = clipEngine.encodeImage(bitmap)
                        MobileClipEngine.quantizeToInt8(vec)
                    } catch (e: Exception) {
                        Log.w(TAG, "MobileCLIP embed failed for ${img.id}", e)
                        null
                    }
                }
                ocrDeferred.await() to embedDeferred.await()
            }

            IndexedRecordWrite(
                media = IndexedMedia(
                    mediaId = img.id,
                    dateModified = img.dateModified,
                    dateTaken = img.dateTaken,
                    displayName = img.displayName,
                    bucketName = img.bucketName,
                    ocrText = ocrText,
                    hasEmbedding = embeddingBytes != null,
                    indexedAt = System.currentTimeMillis()
                ),
                quantizedEmbedding = embeddingBytes
            )
        } finally {
            bitmap.recycle()
        }
    }

    private fun loadUprightBitmap(uri: Uri, orientation: Int): Bitmap? {
        try {
            val thumb = context.contentResolver.loadThumbnail(
                uri,
                Size(MAX_DIMENSION, MAX_DIMENSION),
                null
            )
            val maxEdge = maxOf(thumb.width, thumb.height)
            val minEdge = minOf(thumb.width, thumb.height)
            // Reject narrow thumbnails on tall/wide memes so small caption text remains crisp for OCR
            val sharpEnough = maxEdge >= MIN_OCR_DIMENSION && !(maxEdge >= 960 && minEdge < 480)
            if (sharpEnough) {
                return thumb
            }
            thumb.recycle()
        } catch (_: Exception) {
            // Fallback to stream decode
        }

        val raw = decodeScaledBitmap(uri, MAX_DIMENSION) ?: return null
        if (orientation == 0) return raw

        val matrix = Matrix().apply { postRotate(orientation.toFloat()) }
        val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
        if (rotated !== raw) raw.recycle()
        return rotated
    }

    private fun decodeScaledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream: InputStream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val w = boundsOpts.outWidth
            val h = boundsOpts.outHeight
            if (w <= 0 || h <= 0) return null

            var sampleSize = 1
            val longEdge = maxOf(w, h)
            while (longEdge / (sampleSize * 2) >= maxDim) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            context.contentResolver.openInputStream(uri)?.use { stream: InputStream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decode $uri", e)
            null
        }
    }

    companion object {
        private const val TAG = "SemanticIndexer"
        private const val MAX_DIMENSION = 1280
        private const val MIN_OCR_DIMENSION = 640
        private const val BATCH_SIZE = 40
        private const val WORKER_CONCURRENCY = 3
        private const val OCR_WORKER_CONCURRENCY = 4
    }
}
