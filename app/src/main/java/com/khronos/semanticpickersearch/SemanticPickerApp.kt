package com.khronos.semanticpickersearch

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.khronos.semanticpickersearch.data.AppPrefs
import com.khronos.semanticpickersearch.data.SemanticSearchDatabase
import com.khronos.semanticpickersearch.indexer.SemanticIndexingStateHolder
import com.khronos.semanticpickersearch.indexer.SemanticIndexingWorker
import com.khronos.semanticpickersearch.ml.MobileClipEngine

class SemanticPickerApp : Application() {

    lateinit var database: SemanticSearchDatabase
        private set

    lateinit var prefs: AppPrefs
        private set

    lateinit var clipEngine: MobileClipEngine
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        database = SemanticSearchDatabase(this)
        prefs = AppPrefs(this)
        clipEngine = MobileClipEngine(this)
        SemanticIndexingStateHolder.refreshStats(database)
        createNotificationChannel()

        if (prefs.isAutoIndexEnabled()) {
            SemanticIndexingWorker.enableAutoIndexing(this)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            INDEXING_CHANNEL_ID,
            getString(R.string.indexing_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.indexing_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        const val INDEXING_CHANNEL_ID = "semantic_picker_indexing"

        @Volatile
        lateinit var instance: SemanticPickerApp
            private set
    }
}
