package com.pokegrade.core

import com.pokegrade.core.grading.PsaClient
import com.pokegrade.core.grading.SlabCodeParser
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PsaClientTest {
    @Test
    fun parsesBarcodesAndQrLinks() {
        assertEquals("84512345", SlabCodeParser.parse("84512345")?.cert)
        assertNull(SlabCodeParser.parse("84512345")?.company)
        SlabCodeParser.parse("https://www.psacard.com/cert/84512345/psa")!!.let { assertEquals("PSA", it.company); assertEquals("84512345", it.cert) }
        assertEquals("CGC", SlabCodeParser.parse("https://www.cgccards.com/certlookup/4012345001/")?.company)
        assertEquals("BGS", SlabCodeParser.parse("https://www.beckett.com/grading/card-lookup?item_type=BGS&item_id=0012345678")?.company)
        assertNull(SlabCodeParser.parse("hello world"))
        assertNull(SlabCodeParser.parse("123"))
    }

    @Test
    fun parsesCertAndPopulation() {
        val cert = PsaClient.parseCert("84512345", Json.parseToJsonElement("""
            {"PSACert":{"CertNumber":"84512345","SpecID":10931234,"Year":"2023","Brand":"POKEMON SV 151",
             "Subject":"CHARIZARD EX","CardNumber":"199","Variety":"SPECIAL ILLUSTRATION RARE",
             "CardGrade":"GEM MT 10","TotalPopulation":5321,"PopulationHigher":0},"DNACert":null}
        """))
        assertTrue(cert.found)
        assertEquals(10.0, cert.grade)
        assertEquals(5321, cert.population)
        assertEquals(0, cert.populationHigher)
        assertEquals(10931234L, cert.specId)
        assertEquals("2023 POKEMON SV 151 CHARIZARD EX #199 SPECIAL ILLUSTRATION RARE", cert.description)

        val withPop = PsaClient.withPopulation(cert, Json.parseToJsonElement("""
            {"SpecID":10931234,"Description":"x","PSAPop":{"Total":9000,"Auth":3,"Grade1":2,"Grade8":120,"Grade8_5":10,"Grade9":2400,"Grade9Q":1,"Grade10":5321}}
        """))
        assertEquals(9000, withPop.popTotal)
        assertEquals(listOf("10", "9", "8.5", "8", "1"), withPop.popByGrade.keys.toList())
        assertEquals(2400, withPop.popByGrade["9"])
    }

    @Test
    fun notFoundAndGrades() {
        assertTrue(!PsaClient.parseCert("1", Json.parseToJsonElement("""{"PSACert":null}""")).found)
        assertEquals(8.0, PsaClient.gradeNumber("NM-MT 8"))
        assertNull(PsaClient.gradeNumber("AUTHENTIC"))
    }
}
