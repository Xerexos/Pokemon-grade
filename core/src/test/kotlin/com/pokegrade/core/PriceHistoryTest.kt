package com.pokegrade.core

import com.pokegrade.core.catalog.CardMarket
import com.pokegrade.core.catalog.CardMarketPrices
import com.pokegrade.core.catalog.CardSet
import com.pokegrade.core.catalog.TcgCard
import com.pokegrade.core.catalog.TcgPlayer
import com.pokegrade.core.catalog.TcgPrice
import com.pokegrade.core.pricing.PriceHistoryClient
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PriceHistoryTest {
    private val day = 20798L // 2026-12-11
    private val index = """{"updated":"2026-12-11","sets":{"sv3pt5":{"name":"151","tcgdex":"sv03.5","file":"sv3pt5.json.gz"}}}"""
    private val set = """{"set":"sv3pt5","name":"151","updated":"2026-12-11","seeded":{"199":true},
        "cards":{"199":{"tcgplayer:holofoil":[[20797,323.37],[20798,355.71]],"cardmarket":[[20782,272.73],[20794,273.75],[20797,235.71]]}}}"""

    private fun gzip(s: String) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(s.toByteArray()) } }.toByteArray()

    private fun client(today: Long = day) = PriceHistoryClient(
        base = "x",
        fetch = { url -> if (url.endsWith("index.json")) index.toByteArray() else gzip(set) },
        now = { today * 86_400_000L + 3_600_000L },
    )

    private fun card(id: String = "sv03.5-199", setId: String = "sv03.5", number: String = "199", market: Double = 355.71) = TcgCard(
        id = id, name = "Charizard ex", number = number, set = CardSet(id = setId, name = "151"),
        tcgplayer = TcgPlayer(prices = mapOf("holofoil" to TcgPrice(market = market))),
        cardmarket = CardMarket(prices = CardMarketPrices(trendPrice = 235.71)),
    )

    @Test
    fun findsATcgDexCardAndItsHistory() {
        val s = client().forCard(card())
        assertEquals(listOf("tcgplayer:holofoil", "cardmarket"), s.map { it.key })
        val tp = s[0]
        assertEquals("$", tp.currency)
        assertEquals(355.71, tp.last)
        assertEquals(323.37, tp.priceOn(20797))
        val (abs, frac) = tp.change(20797)!!
        assertEquals(32.34, abs, 1e-9)
        assertTrue(frac > 0.09 && frac < 0.11)
        assertEquals("€", s[1].currency)
        assertTrue(s[1].seeded)
    }

    @Test
    fun matchesPaddedNumbersAndOtherIds() {
        assertEquals(2, client().forCard(card(number = "0199")).size)
        assertEquals(2, client().forCard(card(id = "ptcg:sv3pt5-199", setId = "sv3pt5")).size)
        assertEquals(0, client().forCard(card(number = "5")).size)
    }

    @Test
    fun addsTodaysLivePriceWhenNewer() {
        val s = client(today = day + 2).forCard(card(market = 400.0))[0]
        assertEquals(400.0, s.last)
        assertEquals(day + 2, s.points.last().day)
        assertEquals(355.71, s.priceOn(day + 1))
    }

    @Test
    fun numbersNormaliseLikeTheArchive() {
        assertEquals("1", PriceHistoryClient.normNumber("001"))
        assertEquals("TG5", PriceHistoryClient.normNumber("TG05"))
        assertEquals("SWSH50", PriceHistoryClient.normNumber("swsh050"))
    }
}
