package com.pokegrade.core

import com.pokegrade.core.grading.GradePrediction
import com.pokegrade.core.grading.RawTestSet
import com.pokegrade.core.grading.RealGrade
import com.pokegrade.core.grading.SubGrades
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RawTestSetTest {
    private fun pred(g: Double, reliable: Boolean = true) =
        GradePrediction(g, g - 0.5, g + 0.5, SubGrades(g, g, g, g), reliable)

    private val entries = listOf(
        RawTestSet.Entry("a.jpg", "Pikachu", "Base", "58/102", pred(9.0), RealGrade("PSA", 9.0, "123")),
        RawTestSet.Entry("b.jpg", "Charizard, Holo", "Base", "4/102", pred(8.0), RealGrade("CGC", 9.5)),
        RawTestSet.Entry("c.jpg", "Mew", null, null, pred(7.0, reliable = false), RealGrade("PSA", 6.0)),
        RawTestSet.Entry("d.jpg", "Eevee", null, null, pred(10.0), null), // not back yet
    )

    @Test
    fun accuracyUsesOnlyCardsWithARealGrade() {
        val acc = RawTestSet.accuracy(entries)!!
        assertEquals(3, acc.photos)
        assertEquals(2, acc.gradable) // the unreliable one doesn't count
        assertEquals(0.5, acc.withinOne)
        assertEquals(0.5, acc.rangeHit)
        assertEquals(-0.75, acc.bias)
        assertNull(RawTestSet.accuracy(entries.takeLast(1)))
    }

    @Test
    fun labelsCsvMatchesTheGradesTool() {
        val lines = RawTestSet.labelsCsv(entries).trim().lines()
        assertEquals(4, lines.size) // header + 3 graded cards
        assertEquals("a.jpg,9,PSA,123,9.0,8.5,9.5,true,Pikachu,Base,58/102", lines[1])
        // The tools reader takes the first two columns.
        assertEquals(listOf("b.jpg", "9.5"), lines[2].split(',').take(2))
        assertEquals(true, lines[2].contains("\"Charizard, Holo\""))
    }

    @Test
    fun parsesTypedGrades() {
        assertEquals(9.0, RawTestSet.parseGrade("9"))
        assertEquals(8.5, RawTestSet.parseGrade(" 8,5 "))
        assertEquals(10.0, RawTestSet.parseGrade("10"))
        assertNull(RawTestSet.parseGrade("8.3"))
        assertNull(RawTestSet.parseGrade("11"))
        assertNull(RawTestSet.parseGrade("0"))
        assertNull(RawTestSet.parseGrade("ten"))
    }
}
