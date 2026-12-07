package com.khronos.semanticpickersearch.provider

import android.content.ContentUris
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Point
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.CloudMediaProvider
import android.provider.CloudMediaProviderContract
import android.provider.CloudMediaProviderContract.Capabilities
import android.provider.CloudMediaProviderContract.MediaCollectionInfo
import android.provider.CloudMediaProviderContract.MediaColumns
import android.provider.CloudMediaProviderContract.SearchSuggestionColumns
import android.provider.MediaStore
import android.util.Log
import com.khronos.semanticpickersearch.MainActivity
import com.khronos.semanticpickersearch.SemanticPickerApp
import com.khronos.semanticpickersearch.data.SearchMode
import java.io.FileNotFoundException

class SemanticCloudMediaProvider : CloudMediaProvider() {

    private val app by lazy { context!!.applicationContext as SemanticPickerApp }

    override fun onCreate(): Boolean = true

    override fun onGetCapabilities(): Capabilities {
        return Capabilities.Builder()
            .setSearchEnabled(true)
            .setMediaCategoriesEnabled(false)
            .build()
    }

    override fun onGetMediaCollectionInfo(extras: Bundle): Bundle {
        return Bundle().apply {
            putString(MediaCollectionInfo.MEDIA_COLLECTION_ID, COLLECTION_ID)
            putLong(MediaCollectionInfo.LAST_MEDIA_SYNC_GENERATION, SYNC_GENERATION)
            putString(MediaCollectionInfo.ACCOUNT_NAME, "On-device MobileCLIP + OCR")
            putParcelable(
                MediaCollectionInfo.ACCOUNT_CONFIGURATION_INTENT,
                Intent(context, MainActivity::class.java)
            )
        }
    }

    override fun onQueryMedia(extras: Bundle): Cursor {
        return MatrixCursor(MEDIA_PROJECTION).apply {
            setExtras(collectionExtras())
        }
    }

    override fun onQueryDeletedMedia(extras: Bundle): Cursor {
        return MatrixCursor(arrayOf(MediaColumns.ID)).apply {
            setExtras(collectionExtras())
        }
    }

    override fun onQuerySearchSuggestions(
        prefixText: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val cursor = MatrixCursor(SUGGESTION_PROJECTION)
        if (cancellationSignal?.isCanceled == true) return cursor

        val clean = prefixText.trim().lowercase()
        val suggestions = DEFAULT_PROMPTS.filter {
            clean.isEmpty() || it.contains(clean)
        }.take(extras.getInt(EXTRA_PAGE_SIZE, 8))

        for (s in suggestions) {
            cursor.addRow(
                arrayOf<Any?>(
                    s,
                    "q:$s",
                    CloudMediaProviderContract.SEARCH_SUGGESTION_TEXT,
                    null
                )
            )
        }
        return cursor
    }

    override fun onSearchMedia(
        suggestedMediaSetId: String,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val text = extras.getString("search_text")
        return executeSearch(suggestedMediaSetId, text, extras, cancellationSignal)
    }

    override fun onSearchMedia(
        suggestedMediaSetId: String,
        fallbackSearchText: String?,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val text = fallbackSearchText?.takeIf { it.isNotBlank() }
            ?: extras.getString("search_text")
        return executeSearch(suggestedMediaSetId, text, extras, cancellationSignal)
    }

    private fun executeSearch(
        suggestedMediaSetId: String,
        searchText: String?,
        extras: Bundle,
        cancellationSignal: CancellationSignal?
    ): Cursor {
        val cursor = MatrixCursor(SEARCH_MEDIA_PROJECTION).apply {
            setExtras(collectionExtras())
        }
        if (cancellationSignal?.isCanceled == true) return cursor

        val rawQuery = when {
            !searchText.isNullOrBlank() -> searchText
            suggestedMediaSetId.isNotBlank() -> suggestedMediaSetId.removePrefix("q:")
            else -> ""
        }.trim()

        if (rawQuery.isEmpty()) return cursor

        val pageSize = extras.getInt(EXTRA_PAGE_SIZE, 120).coerceIn(1, 300)
        val textEmbedding = try {
            app.clipEngine.encodeText(rawQuery)
        } catch (e: Exception) {
            Log.e(TAG, "Text encoding failed for '$rawQuery'", e)
            null
        }

        val hits = app.database.hybridSearch(
            query = rawQuery,
            textEmbedding = textEmbedding,
            mode = SearchMode.HYBRID,
            limit = pageSize
        )
        Log.d(TAG, "Semantic search '$rawQuery' -> ${hits.size} hits")

        for (hit in hits) {
            if (cancellationSignal?.isCanceled == true) break
            val localUri = ContentUris.withAppendedId(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                hit.media.mediaId
            )
            cursor.addRow(
                arrayOf<Any?>(
                    "sem_${hit.media.mediaId}",
                    localUri.toString()
                )
            )
        }
        return cursor
    }

    override fun onOpenMedia(
        mediaId: String,
        extras: Bundle?,
        cancellationSignal: CancellationSignal?
    ): ParcelFileDescriptor {
        val numericId = mediaId.removePrefix("sem_").toLongOrNull()
            ?: throw FileNotFoundException("Invalid mediaId: $mediaId")
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, numericId)
        return context!!.contentResolver.openFileDescriptor(uri, "r", cancellationSignal)
            ?: throw FileNotFoundException("Unable to open $uri")
    }

    override fun onOpenPreview(
        mediaId: String,
        size: Point,
        extras: Bundle?,
        cancellationSignal: CancellationSignal?
    ): AssetFileDescriptor {
        val numericId = mediaId.removePrefix("sem_").toLongOrNull()
            ?: throw FileNotFoundException("Invalid mediaId: $mediaId")
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, numericId)
        val opts = Bundle().apply { putParcelable("android.content.extra.SIZE", size) }
        return context!!.contentResolver.openTypedAssetFileDescriptor(uri, "image/*", opts, cancellationSignal)
            ?: throw FileNotFoundException("Unable to open preview for $uri")
    }

    private fun collectionExtras(): Bundle = Bundle().apply {
        putString(CloudMediaProviderContract.EXTRA_MEDIA_COLLECTION_ID, COLLECTION_ID)
        putLong(CloudMediaProviderContract.EXTRA_SYNC_GENERATION, SYNC_GENERATION)
    }

    companion object {
        private const val TAG = "SemanticSearchCMP"
        private const val COLLECTION_ID = "semantic_picker_search_v1"
        private const val SYNC_GENERATION = 1L
        private const val EXTRA_PAGE_SIZE = "android.provider.extra.PAGE_SIZE"

        private val DEFAULT_PROMPTS = listOf(
            "yellow flower",
            "handwritten notes",
            "wedding invitation card",
            "screenshot of text",
            "receipt or invoice",
            "dark terminal screen",
            "food on plate",
            "outdoor nature"
        )

        private val SEARCH_MEDIA_PROJECTION = arrayOf(
            MediaColumns.ID,
            MediaColumns.MEDIA_STORE_URI
        )

        private val MEDIA_PROJECTION = arrayOf(
            MediaColumns.ID,
            MediaColumns.MEDIA_STORE_URI,
            MediaColumns.MIME_TYPE,
            MediaColumns.DATE_TAKEN_MILLIS,
            MediaColumns.SYNC_GENERATION,
            MediaColumns.SIZE_BYTES
        )

        private val SUGGESTION_PROJECTION = arrayOf(
            SearchSuggestionColumns.DISPLAY_TEXT,
            SearchSuggestionColumns.MEDIA_SET_ID,
            SearchSuggestionColumns.TYPE,
            SearchSuggestionColumns.MEDIA_COVER_ID
        )
    }
}
