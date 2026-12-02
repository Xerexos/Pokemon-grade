package com.pokegrade.core

import com.pokegrade.core.ai.AiCardId
import com.pokegrade.core.catalog.CardTextParser
import com.pokegrade.core.pricing.PriceLinks
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiCardIdTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun chinesePokemonBecomesALookup() {
        val id = json.decodeFromString(
            AiCardId.serializer(),
            """{"game":"pokemon","printed_name":"洗翠 卡蒂狗","english_name":"Hisuian Growlithe","language":"zh-cn",
               "set_name":"","set_code":"","collector_number":"020","set_total":"071","hp":80,"confidence":0.8}""",
        )
        val t = id.toParsedText()
        assertEquals("洗翠 卡蒂狗", t.name)
        assertEquals(80, t.hp)
        assertEquals("020", t.number)
        assertEquals("071", t.setTotal)
        assertEquals(listOf("zh-cn"), t.languages)
        assertNull(t.mtg)
    }

    @Test
    fun europeanPrintFallsBackToEnglish() {
        val t = AiCardId("pokemon", "Glurak-ex", "Charizard ex", "de", collectorNumber = "006").toParsedText()
        assertEquals(listOf("de", "en"), t.languages)
        assertNull(t.hp)
    }

    @Test
    fun unknownLanguageMeansEnglish() {
        assertEquals(listOf("en"), AiCardId("pokemon", "Pikachu", "Pikachu", "other").toParsedText().languages)
    }

    @Test
    fun magicUsesTheEnglishNameAndSetCode() {
        val t = AiCardId("magic", "Blitzschlag", "Lightning Bolt", "de", setCode = "M10", collectorNumber = "0146").toParsedText()
        assertTrue(t.isMagic)
        assertEquals("Lightning Bolt", t.mtg?.name)
        assertEquals("m10", t.mtg?.setCode)
        assertEquals("146", t.mtg?.number)
    }

    @Test
    fun marketplaceSearchUsesTheEnglishName() {
        val text = CardTextParser.parse(emptyList()).copy(name = "卡比兽", number = "045", languages = listOf("zh-cn"))
        assertEquals("pokemon chinese Snorlax 045", PriceLinks.query(text, null, null, englishName = "Snorlax"))
    }
}
