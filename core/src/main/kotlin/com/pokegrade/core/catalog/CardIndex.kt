package com.pokegrade.core.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt

/** One card in the picture index. */
data class IndexEntry(
    val name: String,
    val number: String,
    val setName: String,
    /** pokemontcg.io set id for Pokémon, set code for Magic. */
    val setCode: String,
    val setTotal: String,
    val hp: String,
    val image: String?,
    /** Scryfall id for Magic. */
    val id: String? = null,
)

/** A picture-index match. [score] is the summed similarity of the whole card and the artwork, -2..2. */
data class IndexHit(val entry: IndexEntry, val score: Double, val game: String) {
    /** 0-100, for display. */
    val percent: Int get() = (score / 2 * 100).toInt().coerceIn(0, 100)
    val isMagic get() = game == "magic"

    /** The text the normal database lookup needs to find this card. */
    fun toParsedText(): ParsedCardText {
        val e = entry
        if (isMagic) {
            return ParsedCardText(
                name = e.name, hp = null, number = e.number, setTotal = null, allText = e.name,
                languages = listOf(ScryfallClient.MAGIC), mtg = MtgText(e.name, e.setCode.lowercase(), e.number),
            )
        }
        return ParsedCardText(
            name = e.name, hp = e.hp.toIntOrNull(), number = e.number, setTotal = e.setTotal.ifBlank { null },
            allText = e.name, languages = listOf("en"),
        )
    }
}

/**
 * Recognises cards from a photo: each card's official image is stored as two
 * compressed fingerprints (whole card and artwork), made with the same image
 * model the phone runs. Built by tools/index/build_card_index.py.
 */
class CardIndex private constructor(
    val game: String,
    val built: String,
    val size: Int,
    /** Crop boxes (left, top, right, bottom fractions) for each fingerprint. */
    val crops: List<FloatArray>,
    private val dim: Int,
    private val k: Int,
    private val means: List<FloatArray>,
    private val components: List<FloatArray>,
    private val codes: ByteArray,
    private val entries: List<IndexEntry>,
) {
    val views get() = crops.size

    /** Compressed fingerprint of one view of the photo, unit length. */
    private fun project(view: Int, embedding: FloatArray): FloatArray {
        require(embedding.size == dim) { "Embedding has ${embedding.size} values, the index expects $dim" }
        val mean = means[view]
        val comp = components[view]
        val centred = FloatArray(dim) { embedding[it] - mean[it] }
        val out = FloatArray(k)
        var norm = 0.0
        for (j in 0 until k) {
            var s = 0f
            val row = j * dim
            for (d in 0 until dim) s += comp[row + d] * centred[d]
            out[j] = s
            norm += s * s
        }
        val inv = (1.0 / (sqrt(norm) + 1e-9)).toFloat()
        for (j in 0 until k) out[j] *= inv
        return out
    }

    /**
     * @param embeddings one embedding per view (same order as [crops]), as the
     *        image model outputs them.
     */
    fun search(embeddings: List<FloatArray>, top: Int = 10): List<IndexHit> {
        require(embeddings.size == views) { "Need $views embeddings, got ${embeddings.size}" }
        val q = embeddings.mapIndexed { v, e -> project(v, e) }
        val stride = views * k
        val scores = DoubleArray(size)
        for (i in 0 until size) {
            var s = 0f
            val base = i * stride
            for (v in 0 until views) {
                val qv = q[v]
                val off = base + v * k
                for (j in 0 until k) s += qv[j] * codes[off + j]
            }
            scores[i] = s / 127.0
        }
        return scores.indices.sortedByDescending { scores[it] }.take(top)
            .map { IndexHit(entries[it], scores[it], game) }
    }

    companion object {
        /** Reads an index file (gzip). */
        /**
         * Reads an index, gzipped or plain. Android's build unpacks `.gz` files in
         * `assets/` (and drops the `.gz`), so the bundled copy arrives plain.
         */
        fun read(input: InputStream): CardIndex {
            val buffered = input.buffered(1 shl 16)
            buffered.mark(2)
            val gzipped = buffered.read() == 0x1f && buffered.read() == 0x8b
            buffered.reset()
            val inp = DataInputStream((if (gzipped) GZIPInputStream(buffered, 1 shl 16) else buffered).buffered(1 shl 16))
            val magic = ByteArray(4).also { inp.readFully(it) }
            require(String(magic, Charsets.US_ASCII) == "PGCI") { "Not a card index file" }
            val head = le(inp, 12)
            val version = head.short.toInt()
            require(version == 1) { "Unsupported index version $version" }
            val views = head.short.toInt()
            val count = head.int
            val dim = head.short.toInt() and 0xFFFF
            val k = head.short.toInt() and 0xFFFF
            val crops = ArrayList<FloatArray>()
            val means = ArrayList<FloatArray>()
            val comps = ArrayList<FloatArray>()
            repeat(views) {
                crops += floats(inp, 4)
                means += floats(inp, dim)
                comps += floats(inp, k * dim)
            }
            val codes = ByteArray(count * views * k).also { inp.readFully(it) }
            val metaLen = le(inp, 4).int
            val meta = ByteArray(metaLen).also { inp.readFully(it) }
            val o = Json.parseToJsonElement(String(meta, Charsets.UTF_8)).jsonObject
            fun s(obj: JsonObject, key: String) = (obj[key] as? JsonPrimitive)?.content.orEmpty()
            val entries = o["entries"]!!.jsonArray.map { e ->
                val a = (e as JsonArray).map { (it as? JsonPrimitive)?.content.orEmpty() }
                IndexEntry(
                    name = a.getOrElse(0) { "" }, number = a.getOrElse(1) { "" }, setName = a.getOrElse(2) { "" },
                    setCode = a.getOrElse(3) { "" }, setTotal = a.getOrElse(4) { "" }, hp = a.getOrElse(5) { "" },
                    image = a.getOrNull(6)?.ifBlank { null }, id = a.getOrNull(7)?.ifBlank { null },
                )
            }
            require(entries.size == count) { "Index has ${entries.size} cards, header says $count" }
            return CardIndex(s(o, "game"), s(o, "built"), count, crops, dim, k, means, comps, codes, entries)
        }

        private fun le(inp: DataInputStream, n: Int): ByteBuffer =
            ByteBuffer.wrap(ByteArray(n).also { inp.readFully(it) }).order(ByteOrder.LITTLE_ENDIAN)

        private fun floats(inp: DataInputStream, n: Int): FloatArray {
            val b = le(inp, n * 4)
            return FloatArray(n) { b.float }
        }
    }
}

/** Decides which picture match to trust, using what the phone could read as a cross-check. */
object IndexMatcher {
    /** Picture alone: about 94% of real matches score this high, and ~11% of cards that aren't in the index. */
    const val ACCEPT = 1.15
    /** When the collector number or name read from the card agrees. */
    const val ACCEPT_WITH_TEXT = 0.9

    fun pick(hits: List<IndexHit>, text: ParsedCardText?): IndexHit? {
        if (hits.isEmpty()) return null
        val top = hits.take(5)
        val number = text?.number?.let(::normNumber)?.takeIf { it.isNotEmpty() }
        if (number != null) {
            top.firstOrNull { normNumber(it.entry.number) == number && it.score >= ACCEPT_WITH_TEXT }?.let { return it }
        }
        val name = text?.name?.lowercase()?.filter { it.isLetterOrDigit() }?.takeIf { it.length >= 3 }
        if (name != null) {
            top.firstOrNull { h ->
                val n = h.entry.name.lowercase().filter { it.isLetterOrDigit() }
                h.score >= ACCEPT_WITH_TEXT && (n.contains(name) || name.contains(n))
            }?.let { return it }
        }
        return hits.first().takeIf { it.score >= ACCEPT }
    }

    private fun normNumber(n: String) = n.trim().uppercase().trimStart('0')
}
