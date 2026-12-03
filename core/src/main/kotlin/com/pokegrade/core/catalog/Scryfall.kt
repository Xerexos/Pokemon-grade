package com.pokegrade.core.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder

/** Magic: The Gathering text on a card: what's needed to find the printing. */
@kotlinx.serialization.Serializable
data class MtgText(val name: String?, val setCode: String?, val number: String?)

object MtgTextParser {
    /** Words that only appear on Magic cards (type line, keywords, copyright). */
    private val MTG_WORDS = listOf(
        "creature", "instant", "sorcery", "enchantment", "artifact", "planeswalker", "legendary",
        "wizards of the coast", "flying", "trample", "haste", "lifelink", "deathtouch", "vigilance",
        "flash", "first strike", "battlefield", "graveyard", "mana", "untap", "converge", "scry",
    )
    private val POKEMON_WORDS = listOf(
        "weakness", "resistance", "retreat", "pokémon", "pokemon", "evolves", "stage 1", "stage 2",
        "trainer", "supporter", "nintendo", "game freak", "hp",
    )

    /** True when the text reads like a Magic card rather than a Pokémon card. */
    fun isMagic(allText: String): Boolean {
        val t = allText.lowercase()
        val mtg = MTG_WORDS.count { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(t) } +
            (if (Regex("""\b(creature|artifact|enchantment|land)\s*[—-]\s*\w""").containsMatchIn(t)) 2 else 0)
        val pkm = POKEMON_WORDS.count { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(t) }
        return mtg >= 2 && mtg > pkm
    }

    private val SET_LANG = Regex("""\b([A-Z0-9]{3,5})\s*[•·*.]?\s*(EN|DE|FR|IT|ES|PT|JA|JP|KO|RU|ZHS|ZHT|CS|CT|PH)\b""")
    private val NUM_SLASH = Regex("""\b(\d{1,4})\s*/\s*(\d{1,4})\b""")
    private val NUM_RARITY = Regex("""\b(\d{1,4})\s+([CURMSLTP])\b""")

    fun parse(lines: List<OcrLine>): MtgText {
        // Title bar: top of the card, left part (mana cost sits on the right).
        val name = lines.filter { it.top < 0.11 && it.left < 0.6 }
            .map { it to cleanTitle(it.text) }
            .filter { (_, n) -> n.count { it.isLetter() } >= 3 }
            .maxByOrNull { it.first.height }?.second

        // Collector info: bottom-left corner. Skip copyright/artist lines.
        val bottom = lines.filter { it.top > 0.86 && it.left < 0.6 }
            .filterNot { l -> "©" in l.text || l.text.contains("wizards", true) || l.text.contains("illus", true) }
        val setCode = bottom.firstNotNullOfOrNull { SET_LANG.find(it.text.uppercase())?.groupValues?.get(1) }
            ?.takeIf { it.any { c -> c.isLetter() } }
        val number = bottom.firstNotNullOfOrNull { l ->
            NUM_SLASH.find(l.text)?.groupValues?.get(1)
                ?: NUM_RARITY.find(l.text.uppercase())?.groupValues?.get(1)
                ?: Regex("""^\s*(\d{3,4})\b""").find(l.text)?.groupValues?.get(1)
        }?.trimStart('0')?.ifEmpty { "0" }
        return MtgText(name, setCode?.lowercase(), number)
    }

    /** "Lightning Bolt {R}" / "Lightning Bolt 2R" -> "Lightning Bolt". */
    fun cleanTitle(raw: String): String {
        val words = raw.replace(Regex("""[{}()\[\]©®™•]"""), " ").split(Regex("""\s+""")).filter { it.isNotBlank() }
        // Drop trailing mana-cost junk: tokens with digits or single capital letters (W U B R G C X).
        val kept = words.dropLastWhile { w -> w.any { it.isDigit() } || (w.length <= 2 && w.all { it in "WUBRGCX" }) }
        return kept.joinToString(" ").trim(' ', ',', '.', '-')
    }
}

/**
 * Scryfall (https://scryfall.com/docs/api): every Magic card, with TCGplayer
 * (USD) and Cardmarket (EUR) prices and official images. No key needed.
 */
class ScryfallClient(private val base: String = "https://api.scryfall.com") : CardCatalog {
    private val json = Json { ignoreUnknownKeys = true }
    private val headers = mapOf("User-Agent" to "PokeGrade/1.0", "Accept" to "application/json")

    override fun findCandidates(text: ParsedCardText): List<TcgCard> {
        val m = text.mtg ?: return emptyList()
        val found = LinkedHashMap<String, TcgCard>()
        // 1. Exact printing from set code + collector number.
        if (m.setCode != null && m.number != null) {
            runCatching { getJson("/cards/${enc(m.setCode)}/${enc(m.number)}") }.getOrNull()?.let { o ->
                val c = parse(o)
                if (m.name == null || similar(c.name, m.name)) found[c.id] = c
            }
        }
        // 2. Every printing of the (fuzzy-matched) name, best set/number match first.
        if (m.name != null) {
            val named = runCatching { getJson("/cards/named?fuzzy=${enc(m.name)}") }.getOrNull()?.let { parse(it) }
            if (named != null) {
                val prints = runCatching {
                    (getJson("/cards/search?q=${enc("!\"${named.name}\"")}&unique=prints&order=released")["data"] as? JsonArray)
                        ?.mapNotNull { (it as? JsonObject)?.let(::parse) }
                }.getOrNull() ?: listOf(named)
                prints.sortedByDescending { c ->
                    (if (m.setCode != null && c.set.id.equals(m.setCode, true)) 2 else 0) +
                        (if (m.number != null && c.number.equals(m.number, true)) 1 else 0)
                }.take(12).forEach { found.putIfAbsent(it.id, it) }
            }
        }
        return found.values.toList()
    }

    override fun searchByName(name: String, language: String): List<CardBrief> {
        if (name.isBlank()) return emptyList()
        val o = runCatching { getJson("/cards/search?q=${enc(name.trim())}&unique=prints") }.getOrNull() ?: return emptyList()
        return (o["data"] as? JsonArray).orEmpty().mapNotNull { e ->
            val c = (e as? JsonObject)?.let(::parse) ?: return@mapNotNull null
            CardBrief(c.id, "${c.name} (${c.set.id.uppercase()})", c.number, c.images.small, MAGIC)
        }.take(60)
    }

    override fun getCard(id: String, language: String): TcgCard = parse(getJson("/cards/${enc(id.removePrefix(PREFIX))}"))

    private fun getJson(path: String): JsonObject =
        json.parseToJsonElement(Http.get(base + path, headers, attempts = 2)).jsonObject

    internal fun parse(o: JsonObject): TcgCard {
        fun s(obj: JsonObject?, k: String) = (obj?.get(k) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        val prices = o["prices"] as? JsonObject
        fun price(k: String) = s(prices, k)?.toDoubleOrNull()
        // Double-faced cards keep their images on each face.
        val images = (o["image_uris"] as? JsonObject)
            ?: ((o["card_faces"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("image_uris") as? JsonObject
        val tp = buildMap {
            price("usd")?.let { put("normal", TcgPrice(market = it)) }
            price("usd_foil")?.let { put("foil", TcgPrice(market = it)) }
            price("usd_etched")?.let { put("etched", TcgPrice(market = it)) }
        }
        return TcgCard(
            id = PREFIX + s(o, "id").orEmpty(),
            language = s(o, "lang") ?: "en",
            name = s(o, "printed_name") ?: s(o, "name").orEmpty(),
            supertype = "Magic",
            subtypes = listOfNotNull(s(o, "type_line")),
            number = s(o, "collector_number").orEmpty(),
            rarity = s(o, "rarity")?.replaceFirstChar { it.uppercase() },
            artist = s(o, "artist"),
            set = CardSet(id = s(o, "set").orEmpty(), name = s(o, "set_name").orEmpty(), releaseDate = s(o, "released_at")),
            images = CardImages(small = s(images, "small"), large = s(images, "large") ?: s(images, "normal")),
            tcgplayer = if (tp.isEmpty()) null else TcgPlayer(
                url = s(o["purchase_uris"] as? JsonObject, "tcgplayer"),
                prices = tp,
            ),
            cardmarket = price("eur")?.let { CardMarket(url = s(o["purchase_uris"] as? JsonObject, "cardmarket"), prices = CardMarketPrices(trendPrice = it)) },
        )
    }

    private fun similar(a: String, b: String): Boolean {
        val x = a.lowercase().filter { it.isLetter() }
        val y = b.lowercase().filter { it.isLetter() }
        return x.contains(y) || y.contains(x) || x.take(5) == y.take(5)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    companion object {
        const val PREFIX = "mtg:"
        const val MAGIC = "mtg"
    }
}

/**
 * Sends each card to the right database: Magic to Scryfall, everything else to
 * TCGdex, with pokemontcg.io as the backup when TCGdex is down.
 */
class GameCatalog(
    private val pokemon: CardCatalog = FallbackCatalog(TcgDexClient(), PokemonTcgIoClient()),
    private val magic: ScryfallClient = ScryfallClient(),
) : CardCatalog {
    override fun findCandidates(text: ParsedCardText) =
        if (text.mtg != null) magic.findCandidates(text) else pokemon.findCandidates(text)

    override fun searchByName(name: String, language: String) =
        if (language == ScryfallClient.MAGIC) magic.searchByName(name, language) else pokemon.searchByName(name, language)

    override fun getCard(id: String, language: String) =
        if (id.startsWith(ScryfallClient.PREFIX)) magic.getCard(id, language) else pokemon.getCard(id, language)
}

/** True for Magic cards from Scryfall. */
val TcgCard.isMagic: Boolean get() = id.startsWith(ScryfallClient.PREFIX)

private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
