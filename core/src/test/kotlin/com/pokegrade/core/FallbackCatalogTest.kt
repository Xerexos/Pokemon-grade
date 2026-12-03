package com.pokegrade.core

import com.pokegrade.core.catalog.CardBrief
import com.pokegrade.core.catalog.CardCatalog
import com.pokegrade.core.catalog.CardSet
import com.pokegrade.core.catalog.CardTextParser
import com.pokegrade.core.catalog.FallbackCatalog
import com.pokegrade.core.catalog.OcrLine
import com.pokegrade.core.catalog.ParsedCardText
import com.pokegrade.core.catalog.PokemonTcgIoClient
import com.pokegrade.core.catalog.TcgApiException
import com.pokegrade.core.catalog.TcgCard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FallbackCatalogTest {
    private class Fake(val tag: String, var fail: Boolean = false) : CardCatalog {
        var calls = 0
        val gotIds = mutableListOf<String>()
        private fun card(id: String) = TcgCard(id = id, name = tag, number = "4", set = CardSet("s", "S"))
        private fun check() { calls++; if (fail) throw TcgApiException("$tag down") }
        override fun findCandidates(text: ParsedCardText) = check().let { listOf(card("$tag-1")) }
        override fun searchByName(name: String, language: String) = check().let { listOf(CardBrief("$tag-1", name, "4", null)) }
        override fun getCard(id: String, language: String) = check().let { gotIds += id; card(id) }
    }

    private val text = CardTextParser.parse(listOf(OcrLine("Charizard", 0.1, 0.03, 0.04), OcrLine("4/102", 0.85, 0.95, 0.01)))

    @Test
    fun usesPrimaryWhenItWorks() {
        val p = Fake("dex"); val f = Fake("ptcg")
        val c = FallbackCatalog(p, f)
        assertEquals("dex", c.findCandidates(text).first().name)
        assertEquals(0, f.calls)
        assertFalse(c.usingFallback)
    }

    @Test
    fun switchesToFallbackAndSkipsPrimaryDuringCooldown() {
        var now = 0L
        val p = Fake("dex", fail = true); val f = Fake("ptcg")
        val c = FallbackCatalog(p, f, cooldownMs = 1000, clock = { now })
        assertEquals("ptcg", c.findCandidates(text).first().name)
        assertTrue(c.usingFallback)
        c.searchByName("Pikachu", "en")
        assertEquals(1, p.calls) // not retried during the cooldown
        now = 2000; p.fail = false
        assertEquals("dex", c.findCandidates(text).first().name)
    }

    @Test
    fun throwsPrimaryErrorWhenBothFail() {
        val c = FallbackCatalog(Fake("dex", fail = true), Fake("ptcg", fail = true))
        val e = assertFailsWith<TcgApiException> { c.findCandidates(text) }
        assertEquals("dex down", e.message)
    }

    @Test
    fun routesIds() {
        val p = Fake("dex", fail = true); val f = Fake("ptcg")
        val c = FallbackCatalog(p, f)
        c.getCard("ptcg:base1-4", "en")
        c.getCard("swsh3-001", "en")
        assertEquals(listOf("ptcg:base1-4", "ptcg:swsh3-1"), f.gotIds)
    }

    @Test
    fun mapsTcgDexIds() {
        assertEquals("base1-4", PokemonTcgIoClient.idFromTcgDex("base1-4"))
        assertEquals("swsh3-1", PokemonTcgIoClient.idFromTcgDex("swsh3-001"))
        assertEquals("swsh45sv-SV001", PokemonTcgIoClient.idFromTcgDex("swsh45sv-SV001"))
    }

    @Test
    fun parsesPokemonTcgIoCard() {
        val o = Json.parseToJsonElement("""
            {"id":"base1-4","name":"Charizard","supertype":"Pokémon","subtypes":["Stage 2"],"hp":"120","number":"4",
             "artist":"Mitsuhiro Arita","rarity":"Rare Holo","level":"76",
             "set":{"id":"base1","name":"Base","series":"Base","printedTotal":102,"total":102,"releaseDate":"1999/01/09"},
             "images":{"small":"https://images.pokemontcg.io/base1/4.png","large":"https://images.pokemontcg.io/base1/4_hires.png"},
             "attacks":[{"name":"Fire Spin","damage":"100","text":"Discard 2 Energy"}],
             "tcgplayer":{"url":"u","updatedAt":"2026/10/15","prices":{"holofoil":{"low":300.0,"market":450.5,"directLow":null}}},
             "cardmarket":{"prices":{"trendPrice":400.0,"avg30":410.0,"germanProLow":0.0}}}
        """).jsonObject
        val card = PokemonTcgIoClient().parse(o)
        assertEquals("ptcg:base1-4", card.id)
        assertEquals("en", card.language)
        assertEquals(102, card.set.printedTotal)
        assertEquals(450.5, card.tcgplayer!!.prices["holofoil"]!!.market)
        assertEquals(400.0, card.cardmarket!!.prices!!.trendPrice)
        assertEquals("Fire Spin", card.attacks.single().name)
    }
}
