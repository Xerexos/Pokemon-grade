package com.pokegrade.core.pricing

import com.pokegrade.core.catalog.Http
import com.pokegrade.core.catalog.PokemonTcgIoClient
import com.pokegrade.core.catalog.TcgCard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.util.zip.GZIPInputStream

/** One day's price. [day] = days since 1970-01-01. */
data class PricePoint(val day: Long, val price: Double)

/** One price line for a card, e.g. TCGplayer holofoil market price in USD. */
data class PriceSeries(
    /** "tcgplayer:holofoil", "cardmarket", ... */
    val key: String,
    val label: String,
    /** "$" or "€". */
    val currency: String,
    /** Sorted by day; the price holds until the next point. */
    val points: List<PricePoint>,
    /** Last day the archive checked this price (the line runs flat to here). */
    val checkedDay: Long,
    /** True when the earliest points come from Cardmarket's 30/7/1-day averages. */
    val seeded: Boolean = false,
) {
    val last get() = points.lastOrNull()?.price

    /** Price on [day]: the last point on or before it. */
    fun priceOn(day: Long): Double? = points.lastOrNull { it.day <= day }?.price

    /** Change from [fromDay] to the latest price: (absolute, fraction), or null without data. */
    fun change(fromDay: Long): Pair<Double, Double>? {
        val start = priceOn(fromDay) ?: points.firstOrNull()?.price ?: return null
        val end = last ?: return null
        return (end - start) to (if (start > 0) (end - start) / start else 0.0)
    }
}

/**
 * Daily price history from PokéGrade's own archive (built every day by
 * tools/prices/price_history.py and published as GitHub release files).
 */
class PriceHistoryClient(
    private val base: String = "https://github.com/Xerexos/Pokemon-grade/releases/download/price-history",
    private val fetch: (String) -> ByteArray = { Http.getBytes(it) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class IndexSet(val id: String, val name: String, val tcgdex: String?, val file: String)

    private var index: List<IndexSet>? = null
    private var indexAt = 0L
    private val setCache = LinkedHashMap<String, Pair<Long, JsonObject>>()

    /** History for [card], with today's live price from the card lookup added at the end. */
    @Synchronized
    fun forCard(card: TcgCard): List<PriceSeries> {
        val set = findSet(card) ?: return emptyList()
        val data = setFile(set) ?: return emptyList()
        val cards = data["cards"] as? JsonObject ?: return emptyList()
        val number = normNumber(card.number.ifBlank { card.id.substringAfterLast('-') })
        val entry = cards[number] as? JsonObject ?: return emptyList()
        val updated = (data["updated"] as? JsonPrimitive)?.content?.let(::epochDay) ?: today()
        val seeded = (data["seeded"] as? JsonObject)?.containsKey(number) == true
        return parseSeries(entry, updated, seeded).map { withLive(it, card) }
            .sortedWith(compareBy({ !it.key.startsWith("tcgplayer") }, { it.label }))
    }

    private fun findSet(card: TcgCard): IndexSet? {
        val sets = loadIndex() ?: return null
        val ptcgId = card.id.takeIf { it.startsWith(PokemonTcgIoClient.PREFIX) }
            ?.removePrefix(PokemonTcgIoClient.PREFIX)?.substringBeforeLast('-')
        return sets.firstOrNull { ptcgId != null && it.id == ptcgId }
            ?: sets.firstOrNull { card.set.id.isNotBlank() && it.tcgdex == card.set.id }
            ?: sets.firstOrNull { card.set.id.isNotBlank() && it.id == card.set.id }
            ?: normName(card.set.name).takeIf { it.isNotEmpty() }?.let { n -> sets.firstOrNull { normName(it.name) == n } }
    }

    private fun loadIndex(): List<IndexSet>? {
        if (index != null && now() - indexAt < CACHE_MS) return index
        val text = runCatching { fetch("$base/index.json").decodeToString() }.getOrNull() ?: return index
        val sets = (Json.parseToJsonElement(text).jsonObject["sets"] as? JsonObject) ?: return index
        index = sets.entries.mapNotNull { (id, v) ->
            val o = v as? JsonObject ?: return@mapNotNull null
            IndexSet(id, o.s("name").orEmpty(), o.s("tcgdex"), o.s("file") ?: "$id.json.gz")
        }
        indexAt = now()
        return index
    }

    private fun setFile(set: IndexSet): JsonObject? {
        setCache[set.id]?.let { (at, o) -> if (now() - at < CACHE_MS) return o }
        val bytes = runCatching { fetch("$base/${set.file}") }.getOrNull() ?: return setCache[set.id]?.second
        val o = runCatching { parseSetFile(bytes) }.getOrNull() ?: return null
        setCache[set.id] = now() to o
        while (setCache.size > 30) setCache.remove(setCache.keys.first())
        return o
    }

    private fun today() = now() / 86_400_000L

    /** Adds the price the app just looked up, if it's newer than the archive's last day. */
    private fun withLive(s: PriceSeries, card: TcgCard): PriceSeries {
        val live = when {
            s.key.startsWith("tcgplayer:") -> card.tcgplayer?.prices?.get(s.key.removePrefix("tcgplayer:"))?.let { it.market ?: it.mid }
            s.key == "cardmarket" -> card.cardmarket?.prices?.trendPrice
            s.key == "cardmarket:reverse" -> card.cardmarket?.prices?.reverseHoloTrend
            else -> null
        }?.takeIf { it > 0 } ?: return s
        val day = today()
        if (day <= s.checkedDay && s.last == live) return s
        val pts = if (s.last == live) s.points else s.points.filter { it.day < day } + PricePoint(maxOf(day, s.checkedDay), live)
        return s.copy(points = pts, checkedDay = maxOf(day, s.checkedDay))
    }

    companion object {
        private const val CACHE_MS = 6 * 3_600_000L

        fun parseSetFile(bytes: ByteArray): JsonObject {
            val text = if (bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                GZIPInputStream(bytes.inputStream()).use { it.readBytes() }.decodeToString()
            } else bytes.decodeToString()
            return Json.parseToJsonElement(text).jsonObject
        }

        fun parseSeries(entry: JsonObject, checkedDay: Long, seeded: Boolean = false): List<PriceSeries> =
            entry.entries.mapNotNull { (key, v) ->
                val pts = (v as? JsonArray)?.mapNotNull { p ->
                    val a = p as? JsonArray ?: return@mapNotNull null
                    val day = (a.getOrNull(0) as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
                    val price = (a.getOrNull(1) as? JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
                    PricePoint(day, price)
                }?.sortedBy { it.day }.orEmpty()
                if (pts.isEmpty()) null
                else PriceSeries(key, label(key), if (key.startsWith("cardmarket")) "€" else "$", pts, checkedDay,
                    seeded && key.startsWith("cardmarket"))
            }

        fun label(key: String): String = when (key) {
            "cardmarket" -> "Cardmarket trend"
            "cardmarket:reverse" -> "Cardmarket reverse holo"
            else -> "TCGplayer " + when (val v = key.removePrefix("tcgplayer:")) {
                "normal" -> "normal"
                "holofoil" -> "holofoil"
                "reverseHolofoil" -> "reverse holo"
                "1stEditionHolofoil" -> "1st edition holo"
                "1stEditionNormal" -> "1st edition"
                "unlimitedHolofoil" -> "unlimited holo"
                else -> v
            }
        }

        /** Same as the archive builder: "001" -> "1", "TG05" -> "TG5". */
        fun normNumber(n: String): String {
            val m = Regex("""^([A-Za-z]*)0*(\d+)(.*)$""").find(n.trim()) ?: return n.trim().uppercase()
            return m.groupValues[1].uppercase() + m.groupValues[2] + m.groupValues[3]
        }

        fun normName(s: String) = s.lowercase().replace("&", "and").filter { it.isLetterOrDigit() }

        fun epochDay(iso: String): Long? = runCatching { java.time.LocalDate.parse(iso.take(10)).toEpochDay() }.getOrNull()

        private fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.content?.takeIf { it != "null" && it.isNotBlank() }
    }
}
