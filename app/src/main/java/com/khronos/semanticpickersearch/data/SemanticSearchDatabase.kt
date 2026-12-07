package com.khronos.semanticpickersearch.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.khronos.semanticpickersearch.ml.MobileClipEngine
import kotlin.math.sqrt

data class IndexedRecordWrite(
    val media: IndexedMedia,
    val quantizedEmbedding: ByteArray?
)

class SemanticSearchDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private class VectorIndex(
        val mediaIds: LongArray,
        val vectors: ByteArray,
        val norms: FloatArray
    )

    @Volatile
    private var vectorCache: VectorIndex? = null
    private val cacheLock = Any()

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS media_index (
                media_id INTEGER PRIMARY KEY,
                date_modified INTEGER NOT NULL,
                date_taken INTEGER NOT NULL,
                display_name TEXT NOT NULL,
                bucket_name TEXT NOT NULL,
                ocr_text TEXT NOT NULL,
                embedding BLOB,
                indexed_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS media_fts USING fts4(
                ocr_text,
                bucket_name,
                display_name,
                tokenize=unicode61
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS media_fts")
        db.execSQL("DROP TABLE IF EXISTS media_index")
        onCreate(db)
    }

    @Synchronized
    fun upsertBatch(items: List<IndexedRecordWrite>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val insertIndexStmt = db.compileStatement(
                """
                INSERT OR REPLACE INTO media_index
                (media_id, date_modified, date_taken, display_name, bucket_name, ocr_text, embedding, indexed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            )
            val deleteFtsStmt = db.compileStatement("DELETE FROM media_fts WHERE docid = ?")
            val insertFtsStmt = db.compileStatement(
                "INSERT INTO media_fts(docid, ocr_text, bucket_name, display_name) VALUES (?, ?, ?, ?)"
            )

            for (entry in items) {
                val item = entry.media
                insertIndexStmt.clearBindings()
                insertIndexStmt.bindLong(1, item.mediaId)
                insertIndexStmt.bindLong(2, item.dateModified)
                insertIndexStmt.bindLong(3, item.dateTaken)
                insertIndexStmt.bindString(4, item.displayName)
                insertIndexStmt.bindString(5, item.bucketName)
                insertIndexStmt.bindString(6, item.ocrText)
                if (entry.quantizedEmbedding != null) {
                    insertIndexStmt.bindBlob(7, entry.quantizedEmbedding)
                } else {
                    insertIndexStmt.bindNull(7)
                }
                insertIndexStmt.bindLong(8, item.indexedAt)
                insertIndexStmt.executeInsert()

                deleteFtsStmt.clearBindings()
                deleteFtsStmt.bindLong(1, item.mediaId)
                deleteFtsStmt.executeUpdateDelete()

                insertFtsStmt.clearBindings()
                insertFtsStmt.bindLong(1, item.mediaId)
                insertFtsStmt.bindString(2, item.ocrText)
                insertFtsStmt.bindString(3, item.bucketName)
                insertFtsStmt.bindString(4, item.displayName)
                insertFtsStmt.executeInsert()
            }

            insertIndexStmt.close()
            deleteFtsStmt.close()
            insertFtsStmt.close()
            db.setTransactionSuccessful()
            invalidateVectorCache()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun updateOcrBatch(items: List<IndexedMedia>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val updateIndexStmt = db.compileStatement(
                "UPDATE media_index SET ocr_text = ?, display_name = ?, bucket_name = ?, indexed_at = ? WHERE media_id = ?"
            )
            val deleteFtsStmt = db.compileStatement("DELETE FROM media_fts WHERE docid = ?")
            val insertFtsStmt = db.compileStatement(
                "INSERT INTO media_fts(docid, ocr_text, bucket_name, display_name) VALUES (?, ?, ?, ?)"
            )
            for (item in items) {
                updateIndexStmt.clearBindings()
                updateIndexStmt.bindString(1, item.ocrText)
                updateIndexStmt.bindString(2, item.displayName)
                updateIndexStmt.bindString(3, item.bucketName)
                updateIndexStmt.bindLong(4, item.indexedAt)
                updateIndexStmt.bindLong(5, item.mediaId)
                updateIndexStmt.executeUpdateDelete()

                deleteFtsStmt.clearBindings()
                deleteFtsStmt.bindLong(1, item.mediaId)
                deleteFtsStmt.executeUpdateDelete()

                insertFtsStmt.clearBindings()
                insertFtsStmt.bindLong(1, item.mediaId)
                insertFtsStmt.bindString(2, item.ocrText)
                insertFtsStmt.bindString(3, item.bucketName)
                insertFtsStmt.bindString(4, item.displayName)
                insertFtsStmt.executeInsert()
            }
            updateIndexStmt.close()
            deleteFtsStmt.close()
            insertFtsStmt.close()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun getIndexedDates(): Map<Long, Long> {
        val map = HashMap<Long, Long>()
        readableDatabase.rawQuery(
            "SELECT media_id, date_modified FROM media_index WHERE embedding IS NOT NULL",
            null
        ).use { c ->
            while (c.moveToNext()) {
                map[c.getLong(0)] = c.getLong(1)
            }
        }
        return map
    }

    @Synchronized
    fun deleteByIds(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in ids.chunked(200)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val args = chunk.map { it.toString() }.toTypedArray()
                db.delete("media_index", "media_id IN ($placeholders)", args)
                db.delete("media_fts", "docid IN ($placeholders)", args)
            }
            db.setTransactionSuccessful()
            invalidateVectorCache()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("media_fts", null, null)
            db.delete("media_index", null, null)
            db.setTransactionSuccessful()
            invalidateVectorCache()
        } finally {
            db.endTransaction()
        }
    }

    fun getStats(): IndexStats {
        val sql = """
            SELECT
                COUNT(*) AS total,
                SUM(CASE WHEN embedding IS NOT NULL THEN 1 ELSE 0 END) AS with_embed,
                SUM(CASE WHEN LENGTH(TRIM(ocr_text)) > 0 THEN 1 ELSE 0 END) AS with_text,
                COALESCE(MAX(indexed_at), 0) AS last_indexed
            FROM media_index
        """.trimIndent()
        readableDatabase.rawQuery(sql, null).use { c ->
            if (c.moveToFirst()) {
                return IndexStats(
                    indexedCount = c.getInt(0),
                    withEmbeddingsCount = c.getInt(1),
                    withTextCount = c.getInt(2),
                    lastIndexedAt = c.getLong(3)
                )
            }
        }
        return IndexStats()
    }

    fun hybridSearch(
        query: String,
        textEmbedding: FloatArray?,
        mode: SearchMode = SearchMode.HYBRID,
        minSimilarity: Float = DEFAULT_MIN_SIMILARITY,
        limit: Int = 120
    ): List<SearchHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()

        val ocrScores = if (mode != SearchMode.SEMANTIC) {
            queryOcrTextScores(trimmed, maxOf(limit * 2, 250))
        } else {
            emptyMap()
        }

        val simScores = if (mode != SearchMode.OCR_ONLY && textEmbedding != null) {
            scoreVectors(textEmbedding)
        } else {
            emptyMap()
        }

        val maxSim = simScores.values.maxOrNull() ?: 0f
        val effectiveMin = if (maxSim >= 0.26f) {
            maxOf(minSimilarity, maxSim - ADAPTIVE_SCORE_DROP)
        } else {
            minSimilarity
        }

        val candidateIds = LinkedHashSet<Long>()
        candidateIds.addAll(ocrScores.keys)

        if (simScores.isNotEmpty()) {
            val rankedSemantic = simScores.entries
                .asSequence()
                .filter { it.value >= effectiveMin }
                .sortedByDescending { it.value }
                .take(limit)
                .map { it.key }
            for (id in rankedSemantic) {
                candidateIds.add(id)
                if (candidateIds.size >= limit * 2) break
            }
        }

        val metadataIds = if (mode != SearchMode.SEMANTIC && candidateIds.isEmpty()) {
            queryMetadataIds(trimmed, limit).also { candidateIds.addAll(it) }
        } else {
            emptySet()
        }

        if (candidateIds.isEmpty()) return emptyList()

        val mediaMap = fetchMediaByIds(candidateIds)
        val hits = ArrayList<SearchHit>(candidateIds.size)

        for (id in candidateIds) {
            val media = mediaMap[id] ?: continue
            val ocrBonus = ocrScores[id] ?: 0f
            val isOcr = ocrBonus > 0f
            val metaBonus = if (id in metadataIds) 0.12f else 0f
            val sim = simScores[id]
            val combined = ocrBonus + metaBonus + (sim ?: 0.0f)
            hits.add(
                SearchHit(
                    media = media,
                    score = combined,
                    semanticSimilarity = sim,
                    matchedOcr = isOcr
                )
            )
        }

        hits.sortByDescending { it.score }
        return if (hits.size > limit) hits.subList(0, limit) else hits
    }

    private fun queryOcrTextScores(query: String, limit: Int): Map<Long, Float> {
        val scores = LinkedHashMap<Long, Float>()
        val db = readableDatabase
        val tokens = query
            .split(Regex("\\s+"))
            .map { it.replace(Regex("[^\\p{L}\\p{N}_]"), "") }
            .filter { it.isNotEmpty() }

        // 1. FTS4 token/prefix match restricted strictly to ocr_text column (ignores folder/bucket names)
        if (tokens.isNotEmpty()) {
            val matchExpr = tokens.joinToString(" ") { t ->
                if (t.length >= 2) "ocr_text:$t*" else "ocr_text:$t"
            }
            val sql = """
                SELECT m.media_id
                FROM media_fts f
                INNER JOIN media_index m ON m.media_id = f.docid
                WHERE media_fts MATCH ?
                ORDER BY m.date_taken DESC, m.date_modified DESC
                LIMIT ?
            """.trimIndent()
            try {
                db.rawQuery(sql, arrayOf(matchExpr, limit.toString())).use { c ->
                    while (c.moveToNext()) {
                        scores[c.getLong(0)] = 1.05f
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "FTS4 ocr_text match failed for '$matchExpr'", e)
            }
        }

        // 2. Always run LIKE substring match on ocr_text so memes with punctuation, glued lines, or >120 prefix matches are found
        val cleanLikeTokens = query.split(Regex("\\s+")).map { it.trim() }.filter { it.length >= 2 }
        if (cleanLikeTokens.size > 1) {
            val whereClause = cleanLikeTokens.joinToString(" AND ") { "ocr_text LIKE ?" }
            val args = cleanLikeTokens.map { "%$it%" }.toTypedArray() + arrayOf(limit.toString())
            val sql = """
                SELECT media_id FROM media_index
                WHERE $whereClause
                ORDER BY date_taken DESC, date_modified DESC
                LIMIT ?
            """.trimIndent()
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    scores[id] = maxOf(scores[id] ?: 0f, 1.15f)
                }
            }
        }

        val phraseSql = """
            SELECT media_id FROM media_index
            WHERE ocr_text LIKE ?
            ORDER BY date_taken DESC, date_modified DESC
            LIMIT ?
        """.trimIndent()
        db.rawQuery(phraseSql, arrayOf("%$query%", limit.toString())).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                scores[id] = maxOf(scores[id] ?: 0f, 1.35f)
            }
        }

        return scores
    }

    private fun queryMetadataIds(query: String, limit: Int): Set<Long> {
        val out = LinkedHashSet<Long>()
        val likeArg = "%$query%"
        val sql = """
            SELECT media_id FROM media_index
            WHERE bucket_name LIKE ? OR display_name LIKE ?
            ORDER BY date_taken DESC, date_modified DESC
            LIMIT ?
        """.trimIndent()
        readableDatabase.rawQuery(sql, arrayOf(likeArg, likeArg, limit.toString())).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0))
        }
        return out
    }

    private fun scoreVectors(queryVec: FloatArray): Map<Long, Float> {
        val index = getOrLoadVectorIndex()
        val count = index.mediaIds.size
        if (count == 0) return emptyMap()

        val dim = MobileClipEngine.EMBED_DIM
        val vectors = index.vectors
        val norms = index.norms
        val ids = index.mediaIds

        val scores = HashMap<Long, Float>(count)
        for (row in 0 until count) {
            val norm = norms[row]
            if (norm <= 1e-6f) continue
            val base = row * dim
            var dot = 0.0f
            for (d in 0 until dim) {
                dot += vectors[base + d].toFloat() * queryVec[d]
            }
            scores[ids[row]] = dot / norm
        }
        return scores
    }

    private fun getOrLoadVectorIndex(): VectorIndex {
        vectorCache?.let { return it }
        synchronized(cacheLock) {
            vectorCache?.let { return it }
            val idsList = ArrayList<Long>()
            val blobsList = ArrayList<ByteArray>()
            val dim = MobileClipEngine.EMBED_DIM

            readableDatabase.rawQuery(
                "SELECT media_id, embedding FROM media_index WHERE embedding IS NOT NULL ORDER BY date_taken DESC",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val blob = c.getBlob(1)
                    if (blob != null && blob.size == dim) {
                        idsList.add(c.getLong(0))
                        blobsList.add(blob)
                    }
                }
            }

            val count = idsList.size
            val ids = LongArray(count)
            val flat = ByteArray(count * dim)
            val norms = FloatArray(count)

            for (i in 0 until count) {
                ids[i] = idsList[i]
                val blob = blobsList[i]
                System.arraycopy(blob, 0, flat, i * dim, dim)
                var sq = 0.0
                for (d in 0 until dim) {
                    val v = blob[d].toDouble()
                    sq += v * v
                }
                norms[i] = sqrt(sq).toFloat()
            }

            return VectorIndex(ids, flat, norms).also { vectorCache = it }
        }
    }

    private fun invalidateVectorCache() {
        vectorCache = null
    }

    private fun fetchMediaByIds(ids: Collection<Long>): Map<Long, IndexedMedia> {
        val map = HashMap<Long, IndexedMedia>(ids.size)
        val db = readableDatabase
        for (chunk in ids.chunked(200)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            val sql = """
                SELECT media_id, date_modified, date_taken, display_name, bucket_name,
                       ocr_text, (embedding IS NOT NULL), indexed_at
                FROM media_index
                WHERE media_id IN ($placeholders)
            """.trimIndent()
            db.rawQuery(sql, args).use { c ->
                while (c.moveToNext()) {
                    val media = readMediaRow(c)
                    map[media.mediaId] = media
                }
            }
        }
        return map
    }

    private fun readMediaRow(c: Cursor): IndexedMedia = IndexedMedia(
        mediaId = c.getLong(0),
        dateModified = c.getLong(1),
        dateTaken = c.getLong(2),
        displayName = c.getString(3),
        bucketName = c.getString(4),
        ocrText = c.getString(5),
        hasEmbedding = c.getInt(6) == 1,
        indexedAt = c.getLong(7)
    )

    companion object {
        private const val TAG = "SemanticSearchDB"
        private const val DB_NAME = "semantic_picker_search.db"
        private const val DB_VERSION = 1
        const val DEFAULT_MIN_SIMILARITY = 0.22f
        private const val ADAPTIVE_SCORE_DROP = 0.065f
    }
}
