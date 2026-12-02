package com.pokegrade.core

import com.pokegrade.core.catalog.CardSet
import com.pokegrade.core.catalog.TcgCard
import com.pokegrade.core.catalog.TcgPlayer
import com.pokegrade.core.catalog.TcgPrice
import com.pokegrade.core.pricing.GradingWorth
import com.pokegrade.core.pricing.GradingWorthCalculator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GradingWorthTest {
    private fun card(market: Double) = TcgCard(
        id = "x", name = "Test", number = "1", set = CardSet(id = "s", name = "Set"),
        tcgplayer = TcgPlayer(prices = mapOf("holofoil" to TcgPrice(market = market))),
    )

    @Test
    fun cheapCardIsNotWorthGrading() {
        val r = GradingWorthCalculator.evaluate(card(3.0), 9.5, 9.0, 10.0)
        r.forEach { println("$3 card: ${it.grader} gain=${it.expectedGainUsd} ${it.verdict}") }
        assertTrue(r.all { it.verdict == GradingWorth.Verdict.NOT_WORTH_IT })
    }

    @Test
    fun valuableGemCandidateIsWorthGradingWithPsa() {
        val r = GradingWorthCalculator.evaluate(card(120.0), 9.5, 9.0, 10.0)
        r.forEach { println("$120 card: ${it.grader} graded=${it.gradedNetUsd} gain=${it.expectedGainUsd} ${it.verdict} ${it.warning ?: ""}") }
        assertEquals(GradingWorth.Verdict.WORTH_IT, r.first { it.grader == "PSA" }.verdict)
    }

    @Test
    fun wornCardRarelyPays() {
        val r = GradingWorthCalculator.evaluate(card(40.0), 6.0, 5.5, 6.5)
        r.forEach { println("worn $40: ${it.grader} gain=${it.expectedGainUsd} ${it.verdict}") }
        assertTrue(r.none { it.verdict == GradingWorth.Verdict.WORTH_IT })
    }
}
