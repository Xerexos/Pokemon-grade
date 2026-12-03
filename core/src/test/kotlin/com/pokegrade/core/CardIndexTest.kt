package com.pokegrade.core

import com.pokegrade.core.catalog.CardIndex
import com.pokegrade.core.catalog.CardTextParser
import com.pokegrade.core.catalog.IndexMatcher
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.zip.GZIPOutputStream
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CardIndexTest {

    private fun unit(v: FloatArray): FloatArray {
        val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat()
        return FloatArray(v.size) { v[it] / n }
    }

    /** Writes an index the way build_card_index.py does, with identity PCA (k == dim). */
    private fun buildIndex(vectors: List<List<FloatArray>>, names: List<String>, numbers: List<String>): ByteArray {
        val dim = vectors[0][0].size
        val views = vectors[0].size
        val buf = ByteBuffer.allocate(1 shl 20).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("PGCI".toByteArray()).putShort(1).putShort(views.toShort()).putInt(vectors.size)
            .putShort(dim.toShort()).putShort(dim.toShort())
        repeat(views) { v ->
            floatArrayOf(0f, 0f, 1f, 1f).forEach { buf.putFloat(it) }
            repeat(dim) { buf.putFloat(0f) } // mean
            for (j in 0 until dim) for (d in 0 until dim) buf.putFloat(if (j == d) 1f else 0f)
        }
        for (card in vectors) for (v in card) for (x in unit(v)) buf.put((x * 127).roundToInt().coerceIn(-127, 127).toByte())
        val entries = names.indices.joinToString(",") { """["${names[it]}","${numbers[it]}","Set","s1","100","60","https://img/$it.png"]""" }
        val meta = """{"game":"pokemon","built":"2026-12-02","entries":[$entries]}""".toByteArray()
        buf.putInt(meta.size).put(meta)
        val raw = buf.array().copyOf(buf.position())
        return ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(raw) } }.toByteArray()
    }

    @Test
    fun findsTheClosestCard() {
        val rnd = Random(7)
        val dim = 16
        val cards = List(30) { List(2) { FloatArray(dim) { rnd.nextGaussian().toFloat() } } }
        val names = List(30) { "Card$it" }
        val index = CardIndex.read(ByteArrayInputStream(buildIndex(cards, names, List(30) { "%03d".format(it + 1) })))
        assertEquals(30, index.size)
        assertEquals(2, index.views)
        assertEquals("pokemon", index.game)

        // A noisy "photo" of card 12.
        val query = cards[12].map { v -> FloatArray(dim) { v[it] + 0.3f * rnd.nextGaussian().toFloat() } }
        val hits = index.search(query, top = 5)
        assertEquals("Card12", hits[0].entry.name)
        assertTrue(hits[0].score > hits[1].score)
        assertEquals("013", hits[0].entry.number)

        val text = hits[0].toParsedText()
        assertEquals("Card12", text.name)
        assertEquals(60, text.hp)
        assertEquals("100", text.setTotal)
        assertEquals(listOf("en"), text.languages)
    }

    @Test
    fun matcherUsesTheNumberToBreakTies() {
        val rnd = Random(3)
        val dim = 8
        val cards = List(10) { List(2) { FloatArray(dim) { rnd.nextGaussian().toFloat() } } }
        val index = CardIndex.read(ByteArrayInputStream(buildIndex(cards, List(10) { "Pikachu" }, List(10) { "${it + 1}" })))
        val hits = index.search(cards[4], top = 5)
        // Text says #005 -> card index 4, even if the photo were ambiguous.
        val text = CardTextParser.parse(emptyList()).copy(number = "005")
        assertEquals("5", IndexMatcher.pick(hits, text)?.entry?.number)
        // Weak picture match with no text: rejected.
        val weak = hits.map { it.copy(score = 0.6) }
        assertNull(IndexMatcher.pick(weak, null))
    }

    /** Cross-check with an index and query made by the Python builder (set INDEX_FILE and INDEX_QUERY). */
    @Test
    fun matchesThePythonBuilder() {
        val file = System.getenv("INDEX_FILE") ?: return
        val query = File(System.getenv("INDEX_QUERY") ?: return).readLines()
        val index = File(file).inputStream().use { CardIndex.read(it) }
        val expected = query[0]
        val vecs = query.drop(1).map { l -> l.split(',').map { it.toFloat() }.toFloatArray() }
        val hits = index.search(vecs, top = 3)
        println("Kotlin top 3: " + hits.joinToString { "${it.entry.name} #${it.entry.number} ${"%.3f".format(it.score)}" })
        assertEquals(expected, hits[0].entry.name + " #" + hits[0].entry.number)
    }

    /** Android's build unpacks .gz assets, so the bundled index arrives plain. */
    @Test
    fun readsAnIndexThatIsNotGzipped() {
        val gz = buildIndex(listOf(listOf(unit(FloatArray(8) { 1f }))), listOf("Pikachu"), listOf("25"))
        val plain = java.util.zip.GZIPInputStream(ByteArrayInputStream(gz)).readBytes()
        val index = CardIndex.read(ByteArrayInputStream(plain))
        kotlin.test.assertEquals(1, index.size)
    }
}
