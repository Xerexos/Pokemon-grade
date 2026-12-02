package com.pokegrade.core

import com.pokegrade.core.catalog.CardTextParser
import com.pokegrade.core.catalog.GameCatalog
import com.pokegrade.core.catalog.MtgTextParser
import com.pokegrade.core.catalog.OcrLine
import com.pokegrade.core.catalog.isMagic
import com.pokegrade.core.pricing.PriceEstimator
import com.pokegrade.core.pricing.PriceLinks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MagicTest {
    /** OCR of a modern Magic card (Lightning Bolt, M10 #146-style frame). */
    private val bolt = listOf(
        OcrLine("Lightning Bolt R", 0.07, 0.04, 0.035),
        OcrLine("Instant", 0.07, 0.56, 0.025),
        OcrLine("Lightning Bolt deals 3 damage to any target.", 0.08, 0.65, 0.02),
        OcrLine("0146 C", 0.04, 0.93, 0.012),
        OcrLine("M10 • EN Christopher Moeller", 0.04, 0.95, 0.012),
        OcrLine("™ & © 2009 Wizards of the Coast", 0.5, 0.96, 0.01),
    )

    @Test
    fun detectsAndParsesMagic() {
        val t = CardTextParser.parse(bolt)
        assertTrue(t.isMagic, "not detected as Magic")
        assertEquals("Lightning Bolt", t.name)
        assertEquals("m10", t.mtg?.setCode)
        assertEquals("146", t.mtg?.number)
        // Pokémon cards are not Magic.
        val p = CardTextParser.parse(listOf(OcrLine("BASIC Pikachu HP60", 0.05, 0.04, 0.04),
            OcrLine("Weakness Resistance Retreat", 0.1, 0.85, 0.02)))
        assertNull(p.mtg)
        assertEquals("Lightning Bolt", MtgTextParser.cleanTitle("Lightning Bolt {R}"))
        assertEquals("Jace, the Mind Sculptor", MtgTextParser.cleanTitle("Jace, the Mind Sculptor 2UU"))
    }

    @Test
    fun liveScryfallLookup() {
        if (System.getenv("LIVE_API") != "1") return
        val catalog = GameCatalog()
        val cards = catalog.findCandidates(CardTextParser.parse(bolt))
        println(cards.take(3).map { "${it.id} ${it.name} ${it.set.id} #${it.number} usd=${it.tcgplayer?.prices}" })
        val first = cards.first()
        assertTrue(first.isMagic)
        assertEquals("Lightning Bolt", first.name)
        assertEquals("m10", first.set.id)
        assertEquals("146", first.number)
        val p = PriceEstimator.estimate(first, 8.0)
        println(p)
        assertTrue(p.rawMarketUsd != null)
        // Round trip by id, and search.
        assertEquals(first.id, catalog.getCard(first.id).id)
        assertTrue(catalog.searchByName("Lightning Bolt", "mtg").isNotEmpty())
        assertEquals("mtg Lightning Bolt M10 146", PriceLinks.query(CardTextParser.parse(bolt), first, null))
    }
}
