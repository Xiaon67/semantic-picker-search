package com.khronos.semanticpickersearch.indexer

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.khronos.semanticpickersearch.MainActivity
import com.khronos.semanticpickersearch.SemanticPickerApp
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SemanticIndexingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as SemanticPickerApp
        val hasPerm = ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.READ_MEDIA_IMAGES
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPerm) return Result.success()

        val forceReindex = inputData.getBoolean(KEY_FORCE_REINDEX, false)
        val ocrRescanOnly = inputData.getBoolean(KEY_OCR_RESCAN_ONLY, false)
        val isAutoTrigger = inputData.getBoolean(KEY_AUTO_TRIGGER, false)

        if (!indexingMutex.tryLock()) {
            if (forceReindex || ocrRescanOnly) {
                indexingMutex.lock()
            } else {
                // Another indexing pass is already running; mark a follow-up check so progress never flickers.
                pendingAutoRescan.set(true)
                return Result.success()
            }
        }

        val indexer = SemanticIndexer(applicationContext, app.database, app.clipEngine)

        if (!isAutoTrigger) {
            trySetForeground(0, 0, if (ocrRescanOnly) "Re-scanning meme & photo text..." else "Scanning photo library...")
        }

        return try {
            if (ocrRescanOnly) {
                indexer.rescanOcrOnly { processed, total, name ->
                    if (processed % 24 == 0 || processed == total) {
                        trySetForeground(processed, total, name)
                    }
                }
            } else {
                indexer.indexAll(forceReindex = forceReindex) { processed, total, name ->
                    if (!isAutoTrigger || total >= 15) {
                        if (processed % 12 == 0 || processed == total) {
                            trySetForeground(processed, total, name)
                        }
                    }
                }
            }
            if (!isStopped && !ocrRescanOnly && pendingAutoRescan.getAndSet(false)) {
                indexer.indexAll(forceReindex = false) { processed, total, name ->
                    if (processed % 12 == 0 || processed == total) {
                        trySetForeground(processed, total, name)
                    }
                }
            }
            Result.success()
        } catch (e: Exception) {
            if (isStopped) Result.success() else Result.failure()
        } finally {
            indexer.close()
            indexingMutex.unlock()
            if (!isStopped && app.prefs.isAutoIndexEnabled()) {
                scheduleAutoTrigger(applicationContext, replace = false)
            }
        }
    }

    private suspend fun trySetForeground(processed: Int, total: Int, currentName: String) {
        try {
            setForeground(createForegroundInfo(processed, total, currentName))
        } catch (e: Exception) {
            Log.d(TAG, "Running without foreground notification: ${e.message}")
        }
    }

    private fun createForegroundInfo(processed: Int, total: Int, currentName: String): ForegroundInfo {
        val intent = Intent(applicationContext, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (total > 0) "$processed / $total • $currentName" else currentName

        val notification: Notification = NotificationCompat.Builder(
            applicationContext,
            SemanticPickerApp.INDEXING_CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Semantic indexing (MobileCLIP + OCR)")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, processed, total == 0)
            .setContentIntent(pendingIntent)
            .build()

        return ForegroundInfo(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    companion object {
        private const val TAG = "SemanticIndexingWorker"
        const val WORK_NAME = "semantic_media_indexing"
        const val AUTO_TRIGGER_WORK_NAME = "semantic_media_auto_trigger"
        const val PERIODIC_WORK_NAME = "semantic_media_periodic_sync"
        const val KEY_FORCE_REINDEX = "force_reindex"
        const val KEY_OCR_RESCAN_ONLY = "ocr_rescan_only"
        const val KEY_AUTO_TRIGGER = "auto_trigger"
        private const val NOTIFICATION_ID = 2001

        // Process-wide single-flight lock so manual, auto-trigger, and periodic workers never overlap.
        private val indexingMutex = Mutex()
        private val pendingAutoRescan = AtomicBoolean(false)

        fun enqueue(context: Context, forceReindex: Boolean = false) {
            val wm = WorkManager.getInstance(context)
            if (forceReindex) {
                wm.cancelUniqueWork(AUTO_TRIGGER_WORK_NAME)
            }
            val request = OneTimeWorkRequestBuilder<SemanticIndexingWorker>()
                .setInputData(workDataOf(KEY_FORCE_REINDEX to forceReindex))
                .build()
            wm.enqueueUniqueWork(
                WORK_NAME,
                if (forceReindex) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request
            )
        }

        fun enqueueOcrRescan(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(AUTO_TRIGGER_WORK_NAME)
            val request = OneTimeWorkRequestBuilder<SemanticIndexingWorker>()
                .setInputData(workDataOf(KEY_OCR_RESCAN_ONLY to true))
                .build()
            wm.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }

        fun cancel(context: Context) {
            pendingAutoRescan.set(false)
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(AUTO_TRIGGER_WORK_NAME)
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        fun enableAutoIndexing(context: Context) {
            scheduleAutoTrigger(context, replace = false)
            val periodic = PeriodicWorkRequestBuilder<SemanticIndexingWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setInputData(workDataOf(KEY_AUTO_TRIGGER to true))
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                periodic
            )
        }

        fun disableAutoIndexing(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(AUTO_TRIGGER_WORK_NAME)
            wm.cancelUniqueWork(PERIODIC_WORK_NAME)
        }

        fun scheduleAutoTrigger(context: Context, replace: Boolean = false) {
            val constraints = Constraints.Builder()
                .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .setTriggerContentUpdateDelay(2, TimeUnit.SECONDS)
                .setTriggerContentMaxDelay(10, TimeUnit.SECONDS)
                .build()

            val request = OneTimeWorkRequestBuilder<SemanticIndexingWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_AUTO_TRIGGER to true))
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                AUTO_TRIGGER_WORK_NAME,
                if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
