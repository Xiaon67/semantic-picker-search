package com.khronos.semanticpickersearch

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.khronos.semanticpickersearch.indexer.SemanticIndexingStateHolder
import com.khronos.semanticpickersearch.indexer.SemanticIndexingWorker
import com.khronos.semanticpickersearch.ui.MainScreen
import com.khronos.semanticpickersearch.ui.theme.SemanticPickerTheme

class MainActivity : ComponentActivity() {

    private var hasMediaPermission by mutableStateOf(false)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasMediaPermission = checkMediaPermission()
        val app = application as SemanticPickerApp
        if (hasMediaPermission && app.prefs.isAutoIndexEnabled()) {
            SemanticIndexingWorker.enableAutoIndexing(this)
            SemanticIndexingWorker.enqueue(this, forceReindex = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        hasMediaPermission = checkMediaPermission()

        val app = application as SemanticPickerApp
        SemanticIndexingStateHolder.refreshStats(app.database)

        setContent {
            SemanticPickerTheme {
                val indexingState by SemanticIndexingStateHolder.state.collectAsState()
                val autoIndexEnabled by app.prefs.autoIndexEnabled.collectAsState()
                MainScreen(
                    database = app.database,
                    clipEngine = app.clipEngine,
                    indexingState = indexingState,
                    hasMediaPermission = hasMediaPermission,
                    autoIndexEnabled = autoIndexEnabled,
                    onToggleAutoIndex = { enabled ->
                        app.prefs.setAutoIndexEnabled(enabled)
                        if (enabled) {
                            SemanticIndexingWorker.enableAutoIndexing(this)
                            if (hasMediaPermission && !SemanticIndexingStateHolder.state.value.isRunning) {
                                SemanticIndexingWorker.enqueue(this, forceReindex = false)
                            }
                        } else {
                            SemanticIndexingWorker.disableAutoIndexing(this)
                        }
                    },
                    onRequestMediaPermission = { requestRequiredPermissions() },
                    onOpenCloudMediaSettings = { openCloudMediaSettings() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasMediaPermission = checkMediaPermission()
        val app = application as SemanticPickerApp
        if (hasMediaPermission && app.prefs.isAutoIndexEnabled() && !SemanticIndexingStateHolder.state.value.isRunning) {
            SemanticIndexingWorker.enqueue(this, forceReindex = false)
        }
    }

    private fun checkMediaPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_MEDIA_IMAGES
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestRequiredPermissions() {
        val perms = buildList {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun openCloudMediaSettings() {
        val intent = Intent(MediaStore.ACTION_PICK_IMAGES_SETTINGS)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Could not open Cloud media settings: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
