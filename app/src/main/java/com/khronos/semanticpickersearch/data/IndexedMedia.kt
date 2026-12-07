package com.khronos.semanticpickersearch.data

import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore

data class IndexedMedia(
    val mediaId: Long,
    val dateModified: Long,
    val dateTaken: Long,
    val displayName: String,
    val bucketName: String,
    val ocrText: String,
    val hasEmbedding: Boolean,
    val indexedAt: Long
) {
    val contentUri: Uri
        get() = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
}

data class SearchHit(
    val media: IndexedMedia,
    val score: Float,
    val semanticSimilarity: Float?,
    val matchedOcr: Boolean
)

data class IndexStats(
    val indexedCount: Int = 0,
    val withEmbeddingsCount: Int = 0,
    val withTextCount: Int = 0,
    val lastIndexedAt: Long = 0L
)

enum class SearchMode(val label: String) {
    HYBRID("Hybrid (Visual + Text)"),
    SEMANTIC("Visual Meaning"),
    OCR_ONLY("Text (OCR)")
}
