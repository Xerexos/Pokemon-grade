package com.pokegrade.app.data

import android.content.Context
import android.graphics.Bitmap
import com.pokegrade.app.analysis.CardAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** One scanned card, kept on the phone. */
@Serializable
data class ScanRecord(
    val id: String,
    val createdAt: Long,
    /** TCGdex card id and language, when the card was identified. */
    val cardId: String? = null,
    val language: String = "en",
    val name: String,
    /** English name for non-English cards, if known. */
    val englishName: String? = null,
    val setName: String? = null,
    val number: String? = null,
    val rarity: String? = null,
    /** App's estimated grade (PSA-style) and whether it was reliable. */
    val grade: Double? = null,
    val gradeReliable: Boolean = false,
    /** Grade printed on a slab label, when the card is in a slab. */
    val slabCompany: String? = null,
    val slabGrade: Double? = null,
    val slabCert: String? = null,
    val valueUsd: Double? = null,
    val priceSource: String? = null,
    val priceUpdatedAt: Long? = null,
    /** Real-or-fake verdict label at scan time. */
    val verdict: String? = null,
    val thumbnail: String? = null,
    val inCollection: Boolean = false,
    val binder: String = DEFAULT_BINDER,
    val quantity: Int = 1,
) {
    /** Grade shown in lists: the slab's if graded, else the app's estimate. */
    val gradeText: String?
        get() = when {
            slabGrade != null -> "${slabCompany ?: "Slab"} ${fmt(slabGrade)}"
            grade != null && gradeReliable -> "~${fmt(grade)}"
            else -> null
        }

    companion object {
        const val DEFAULT_BINDER = "My collection"
        private fun fmt(v: Double) = if (v % 1.0 == 0.0) v.toInt().toString() else v.toString()
    }
}

/** Total collection value at a point in time, for a value-over-time chart. */
@Serializable
data class ValuePoint(val at: Long, val totalUsd: Double)

@Serializable
private data class StoreFile(
    val scans: List<ScanRecord> = emptyList(),
    val valueHistory: List<ValuePoint> = emptyList(),
)

/**
 * Scan history and collection, stored privately on the phone (app files
 * directory). Nothing here is uploaded.
 */
class ScanStore(context: Context) {
    private val dir = File(context.filesDir, "scans").apply { mkdirs() }
    private val thumbs = File(dir, "thumbs").apply { mkdirs() }
    private val index = File(dir, "index.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Mutex()

    suspend fun load(): Pair<List<ScanRecord>, List<ValuePoint>> = withContext(Dispatchers.IO) {
        lock.withLock { read().let { it.scans to it.valueHistory } }
    }

    /** Insert or replace a scan; saves [thumbnail] the first time. Returns the new list. */
    suspend fun upsert(record: ScanRecord, thumbnail: Bitmap?): List<ScanRecord> = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = read()
            val existing = file.scans.firstOrNull { it.id == record.id }
            var r = record.copy(
                // Collection settings belong to the user, not the scan.
                inCollection = existing?.inCollection ?: record.inCollection,
                binder = existing?.binder ?: record.binder,
                quantity = existing?.quantity ?: record.quantity,
                thumbnail = existing?.thumbnail ?: record.thumbnail,
            )
            if (r.thumbnail == null && thumbnail != null) {
                val name = "${r.id}.jpg"
                File(thumbs, name).outputStream().use {
                    CardAnalyzer.downscale(thumbnail, 480).compress(Bitmap.CompressFormat.JPEG, 85, it)
                }
                r = r.copy(thumbnail = name)
            }
            val others = file.scans.filter { it.id != r.id }
            // Keep the newest 200 history entries; collection cards are always kept.
            val history = (listOf(r) + others).sortedByDescending { it.createdAt }
            val kept = history.filter { it.inCollection } +
                history.filter { !it.inCollection }.take(MAX_HISTORY)
            val dropped = history - kept.toSet()
            dropped.forEach { d -> d.thumbnail?.let { File(thumbs, it).delete() } }
            val out = kept.sortedByDescending { it.createdAt }
            write(file.copy(scans = out))
            out
        }
    }

    suspend fun update(id: String, change: (ScanRecord) -> ScanRecord): List<ScanRecord> = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = read()
            val out = file.scans.map { if (it.id == id) change(it) else it }
            write(file.copy(scans = out))
            out
        }
    }

    suspend fun delete(id: String): List<ScanRecord> = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = read()
            file.scans.firstOrNull { it.id == id }?.thumbnail?.let { File(thumbs, it).delete() }
            val out = file.scans.filter { it.id != id }
            write(file.copy(scans = out))
            out
        }
    }

    /** Replace many records at once (after refreshing prices) and log the collection total. */
    suspend fun replaceAll(records: List<ScanRecord>, totalUsd: Double?): Pair<List<ScanRecord>, List<ValuePoint>> =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = read()
                val byId = records.associateBy { it.id }
                val scans = file.scans.map { byId[it.id] ?: it }
                val history = if (totalUsd != null) (file.valueHistory + ValuePoint(System.currentTimeMillis(), totalUsd)).takeLast(500)
                else file.valueHistory
                write(StoreFile(scans, history))
                scans to history
            }
        }

    fun thumbnailFile(r: ScanRecord): File? = r.thumbnail?.let { File(thumbs, it) }?.takeIf { it.exists() }

    private fun read(): StoreFile =
        if (!index.exists()) StoreFile()
        else runCatching { json.decodeFromString(StoreFile.serializer(), index.readText()) }.getOrDefault(StoreFile())

    private fun write(f: StoreFile) {
        // Write to a temp file then rename, so a crash can't leave a half-written index.
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(json.encodeToString(StoreFile.serializer(), f))
        tmp.renameTo(index)
    }

    companion object {
        const val MAX_HISTORY = 200
    }
}
