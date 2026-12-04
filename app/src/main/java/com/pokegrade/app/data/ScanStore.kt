package com.pokegrade.app.data

import android.content.Context
import android.graphics.Bitmap
import com.pokegrade.app.analysis.CardAnalyzer
import com.pokegrade.core.grading.GradePrediction
import com.pokegrade.core.grading.ManualOutline
import com.pokegrade.core.grading.RealGrade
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
    /** In the raw-card test set: photographed before it was sent for grading. */
    val tracked: Boolean = false,
    val trackedAt: Long? = null,
    /** The app's grade when tracked (or last re-graded), to compare with [real]. */
    val prediction: GradePrediction? = null,
    /** Kept photo files for re-grading: the whole front photo at grading size, and the back card. */
    val photo: String? = null,
    val backPhoto: String? = null,
    /** Outline set by hand on [photo], reused when re-grading. */
    val outline: ManualOutline? = null,
    /** The grade the card really got, once it's back. */
    val real: RealGrade? = null,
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
    private val photos = File(dir, "photos").apply { mkdirs() }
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
                // So is the test set; re-checks keep it.
                tracked = existing?.tracked ?: record.tracked,
                trackedAt = existing?.trackedAt ?: record.trackedAt,
                prediction = existing?.prediction ?: record.prediction,
                photo = existing?.photo ?: record.photo,
                backPhoto = existing?.backPhoto ?: record.backPhoto,
                outline = existing?.outline ?: record.outline,
                real = existing?.real ?: record.real,
            )
            if (r.thumbnail == null && thumbnail != null) {
                val name = "${r.id}.jpg"
                File(thumbs, name).outputStream().use {
                    CardAnalyzer.downscale(thumbnail, 480).compress(Bitmap.CompressFormat.JPEG, 85, it)
                }
                r = r.copy(thumbnail = name)
            }
            val others = file.scans.filter { it.id != r.id }
            // Keep the newest 200 history entries; collection and test-set cards are always kept.
            val history = (listOf(r) + others).sortedByDescending { it.createdAt }
            val kept = history.filter { it.inCollection || it.tracked } +
                history.filter { !it.inCollection && !it.tracked }.take(MAX_HISTORY)
            val dropped = history - kept.toSet()
            dropped.forEach(::deleteFiles)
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
            file.scans.firstOrNull { it.id == id }?.let(::deleteFiles)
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

    fun photoFile(name: String?): File? = name?.let { File(photos, it) }?.takeIf { it.exists() }

    /**
     * Add a scan to the raw-card test set, keeping its photos so it can be
     * re-graded by later versions of the app. [front] is the whole photo at
     * grading size; [back] the back card, if it was scanned.
     */
    suspend fun track(id: String, front: Bitmap, back: Bitmap?, prediction: GradePrediction, outline: ManualOutline?): List<ScanRecord> =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = read()
                val frontName = "${id}_front.jpg"
                File(photos, frontName).outputStream().use { front.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                val backName = back?.let { b ->
                    "${id}_back.jpg".also { n -> File(photos, n).outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                }
                val out = file.scans.map {
                    if (it.id != id) it else it.copy(
                        tracked = true, trackedAt = it.trackedAt ?: System.currentTimeMillis(),
                        prediction = prediction, photo = frontName, backPhoto = backName, outline = outline,
                    )
                }
                write(file.copy(scans = out))
                out
            }
        }

    /** Take a scan out of the test set and delete its kept photos. */
    suspend fun untrack(id: String): List<ScanRecord> = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = read()
            val out = file.scans.map { r ->
                if (r.id != id) r else {
                    listOfNotNull(r.photo, r.backPhoto).forEach { File(photos, it).delete() }
                    r.copy(tracked = false, trackedAt = null, photo = null, backPhoto = null, real = null)
                }
            }
            write(file.copy(scans = out))
            out
        }
    }

    private fun deleteFiles(r: ScanRecord) {
        r.thumbnail?.let { File(thumbs, it).delete() }
        listOfNotNull(r.photo, r.backPhoto).forEach { File(photos, it).delete() }
    }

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
