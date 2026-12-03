package com.pokegrade.core.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder

/**
 * Backup Pokémon catalog: the pokemontcg.io API (English cards only). Its card
 * JSON has the same shape as [TcgCard], so it decodes directly. The API is
 * flaky (many 500/502 responses), so requests are retried more than usual.
 *
 * Card ids carry the [PREFIX] so [FallbackCatalog] can send them back here.
 */
class PokemonTcgIoClient(
    private val apiRoot: String = "https://api.pokemontcg.io/v2",
    private val apiKey: String? = null,
    private val attempts: Int = 5,
) : CardCatalog {

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    override fun findCandidates(text: ParsedCardText): List<TcgCard> {
        val number = text.number?.let(CardTextParser::normalizeNumber)
        val total = text.setTotal?.trimStart('0')?.toIntOrNull()

        val cards = LinkedHashMap<String, TcgCard>()
        if (number != null && total != null) {
            search("number:${q(number)} set.printedTotal:$total")
                .filter { sameNumber(it.number, number) }
                .forEach { cards[it.id] = it }
        }
        if (cards.isEmpty() || text.name != null) {
            for (n in CardTextParser.nameQueries(text.name)) {
                val hits = search("name:${q(n)}" + (number?.let { " number:${q(it)}" } ?: ""))
                    .ifEmpty { if (number != null) search("name:${q(n)}") else emptyList() }
                if (hits.isNotEmpty()) { hits.forEach { cards[it.id] = it }; break }
            }
        }
        return CardRanker.rank(cards.values.filter { CardRanker.plausible(it, text) }, text)
    }

    override fun searchByName(name: String, language: String): List<CardBrief> =
        if (name.isBlank()) emptyList()
        else search("name:${q(name.trim())}").map { CardBrief(it.id, it.name, it.number, it.images.small, "en") }

    override fun getCard(id: String, language: String): TcgCard {
        val raw = id.removePrefix(PREFIX)
        val data = json.parseToJsonElement(get("$apiRoot/cards/${enc(raw)}")).jsonObject["data"] as? JsonObject
            ?: throw TcgApiException("No card $raw on pokemontcg.io")
        return parse(data)
    }

    private fun search(query: String): List<TcgCard> {
        val body = get("$apiRoot/cards?q=${enc(query)}&pageSize=12&select=$FIELDS")
        val arr = json.parseToJsonElement(body).jsonObject["data"] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { (it as? JsonObject)?.let { o -> runCatching { parse(o) }.getOrNull() } }
    }

    internal fun parse(o: JsonObject): TcgCard {
        val card = json.decodeFromJsonElement(TcgCard.serializer(), o)
        return card.copy(id = PREFIX + card.id, language = "en")
    }

    private fun get(url: String) = Http.get(url, apiKey?.let { mapOf("X-Api-Key" to it) } ?: emptyMap(), attempts)

    /** Quote a search value; pokemontcg.io's query syntax needs quotes around spaces. */
    private fun q(s: String) = "\"" + s.replace("\"", "") + "\""
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun sameNumber(a: String, b: String) =
        CardTextParser.normalizeNumber(a).equals(CardTextParser.normalizeNumber(b), ignoreCase = true)

    companion object {
        const val PREFIX = "ptcg:"
        private const val FIELDS = "id,name,supertype,subtypes,hp,number,rarity,artist,set,images,attacks,abilities,tcgplayer,cardmarket"

        /**
         * Best guess at the pokemontcg.io id for a TCGdex id. Older sets match
         * ("base1-4"); TCGdex pads numbers ("swsh3-001") where pokemontcg.io doesn't.
         */
        fun idFromTcgDex(id: String): String {
            val dash = id.lastIndexOf('-')
            if (dash < 0) return id
            val set = id.substring(0, dash)
            val num = id.substring(dash + 1).let { n -> if (n.all(Char::isDigit)) n.trimStart('0').ifEmpty { "0" } else n }
            return "$set-$num"
        }
    }
}

/**
 * Uses [primary] (TCGdex) and switches to [fallback] (pokemontcg.io) when the
 * primary throws: an outage, an expired certificate, server errors. After a
 * failure the primary is skipped for [cooldownMs] so each lookup doesn't wait
 * on timeouts again.
 */
class FallbackCatalog(
    private val primary: CardCatalog,
    private val fallback: CardCatalog,
    private val cooldownMs: Long = 2 * 60_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) : CardCatalog {

    @Volatile private var primaryDownUntil = 0L

    /** True while lookups are going to the fallback. */
    val usingFallback: Boolean get() = clock() < primaryDownUntil

    override fun findCandidates(text: ParsedCardText) =
        either({ it.findCandidates(text) }, { it.findCandidates(text) })

    override fun searchByName(name: String, language: String) =
        either({ it.searchByName(name, language) }, { it.searchByName(name, "en") })

    override fun getCard(id: String, language: String): TcgCard =
        if (id.startsWith(PokemonTcgIoClient.PREFIX)) fallback.getCard(id, language)
        else either({ it.getCard(id, language) }, { it.getCard(PokemonTcgIoClient.PREFIX + PokemonTcgIoClient.idFromTcgDex(id), "en") })

    private fun <T> either(onPrimary: (CardCatalog) -> T, onFallback: (CardCatalog) -> T): T {
        if (!usingFallback) {
            try {
                return onPrimary(primary)
            } catch (e: Exception) {
                primaryDownUntil = clock() + cooldownMs
                return try { onFallback(fallback) } catch (f: Exception) { e.addSuppressed(f); throw e }
            }
        }
        return try {
            onFallback(fallback)
        } catch (f: Exception) {
            // The fallback failed too: maybe the primary is back already.
            primaryDownUntil = 0L
            try { onPrimary(primary) } catch (e: Exception) { primaryDownUntil = clock() + cooldownMs; f.addSuppressed(e); throw f }
        }
    }
}
