package com.pokegrade.core

import com.pokegrade.core.grading.CardGrader
import com.pokegrade.core.grading.GradeModelBlend
import com.pokegrade.core.grading.GradeModelInfo
import com.pokegrade.core.grading.ModelGrade
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GradeModelTest {
    private val grades = (1..10).map { it.toDouble() }
    private val info = GradeModelInfo(inputWidth = 256, inputHeight = 358, grades = grades, blendWeight = 0.5)

    private fun peaked(at: Int) = FloatArray(10) { if (it == at - 1) 0.8f else 0.2f / 9 }

    @Test
    fun readsTheTrainerSettings() {
        val i = GradeModelInfo.parse("""{"version":1,"input_width":256,"input_height":358,
            "grades":[1,2,3,4,5,6,7,8,9,10],"blend_weight":0.4,"built":"2026-12-04",
            "trained_on":"1,200 PSA slabs","test":{"mae":1.1},"extra":"ignored"}""")
        assertEquals(256, i.inputWidth)
        assertEquals(0.4, i.blendWeight)
        assertEquals(10, i.grades.size)
        assertEquals(1.1, i.test["mae"])
    }

    @Test
    fun expectedGradeAndRange() {
        val m = ModelGrade(grades, peaked(9))
        assertTrue(m.expected in 7.5..9.0, "expected ${m.expected}")
        assertEquals(9.0, m.quantile(0.5))
        assertTrue(m.low <= 9.0 && m.high >= 9.0)
    }

    @Test
    fun blendMovesTheGradeHalfwayAndKeepsSubgrades() {
        val measured = CardGrader().grade(SyntheticCard.draw())
        assertTrue(measured.reliable)
        val model = ModelGrade(grades, FloatArray(10) { if (it == 0) 1f else 0f }) // says 1
        val blended = GradeModelBlend.apply(measured, model, info)
        assertEquals(((measured.overall + 1.0) / 2 * 2).let { kotlin.math.round(it) } / 2, blended.overall)
        assertEquals(measured.subGrades, blended.subGrades)
        assertEquals(1.0, blended.modelGrade)
        assertTrue(blended.gradeLow!! <= blended.overall && blended.gradeHigh!! >= blended.overall)
        assertTrue(blended.notes.last().startsWith("Trained grading model: 1.0"))
    }

    @Test
    fun unreliablePhotosAreLeftAlone() {
        val measured = CardGrader().grade(SyntheticCard.draw()).copy(reliable = false)
        val blended = GradeModelBlend.apply(measured, ModelGrade(grades, peaked(1)), info)
        assertEquals(measured, blended)
        assertNull(blended.modelGrade)
    }

    @Test
    fun backWearKeepsTheBlend() {
        val front = CardGrader().grade(SyntheticCard.draw())
        val blended = GradeModelBlend.apply(front, ModelGrade(grades, FloatArray(10) { if (it == 5) 1f else 0f }), info)
        // A clean back changes nothing.
        val combined = CardGrader.combineWithBack(blended, front)
        assertEquals(blended.overall, combined.overall)
    }
}
