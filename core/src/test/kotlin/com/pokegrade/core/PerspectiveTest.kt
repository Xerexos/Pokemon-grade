package com.pokegrade.core

import com.pokegrade.core.grading.CardGrader
import com.pokegrade.core.image.Homography
import com.pokegrade.core.image.Pt
import com.pokegrade.core.image.RgbImage
import com.pokegrade.core.image.warp
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PerspectiveTest {
    private val grader = CardGrader()

    /**
     * [img] as if photographed at an angle: the top edge of the picture shrinks by
     * [topShrink] (camera tilted towards the bottom of the card) and the left edge
     * by [leftShrink] (camera off to the right), as fractions of the picture.
     */
    private fun keystone(img: RgbImage, topShrink: Double = 0.0, leftShrink: Double = 0.0): RgbImage {
        val w = img.width.toDouble(); val h = img.height.toDouble()
        val dx = w * topShrink / 2; val dy = h * leftShrink / 2
        val out = listOf(Pt(dx, dy), Pt(w - dx, 0.0), Pt(w, h), Pt(0.0, h - dy))
        val src = listOf(Pt(0.0, 0.0), Pt(w, 0.0), Pt(w, h), Pt(0.0, h))
        return img.warp(Homography.between(out, src), img.width, img.height)
    }

    @Test
    fun homographyMapsCornersExactly() {
        val from = listOf(Pt(10.0, 5.0), Pt(200.0, 20.0), Pt(190.0, 300.0), Pt(0.0, 280.0))
        val to = listOf(Pt(0.0, 0.0), Pt(100.0, 0.0), Pt(100.0, 140.0), Pt(0.0, 140.0))
        val h = Homography.between(from, to)
        from.zip(to).forEach { (f, t) ->
            val m = h.map(f.x, f.y)
            assertEquals(t.x, m.x, 1e-6); assertEquals(t.y, m.y, 1e-6)
        }
    }

    @Test
    fun straightPhotosAreNotWarped() {
        assertNull(grader.estimatePerspective(SyntheticCard.draw(text = true)))
        assertNull(grader.grade(SyntheticCard.draw(text = true)).perspective)
    }

    @Test
    fun angledPhotoIsFlattenedAndCenteringRecovered() {
        // An off-centre card: thin top border, thick bottom one; thin left, thick right.
        val straight = SyntheticCard.draw(borderL = 22, borderR = 42, borderT = 24, borderB = 44, text = true)
        val truth = grader.grade(straight).centering
        val angled = keystone(straight, topShrink = 0.14, leftShrink = 0.08)

        val fix = grader.estimatePerspective(angled)
        assertNotNull(fix, "the angle should be detected")
        assertTrue(fix.degrees > 3, "degrees ${fix.degrees}")

        val flat = grader.grade(angled)
        assertNotNull(flat.perspective)
        assertTrue(flat.reliable, "issues: ${flat.reliabilityIssues}")
        assertTrue(flat.notes.any { "taken at an angle" in it })
        // Within 3 percentage points of the straight photo's centering...
        assertTrue(abs(flat.centering.leftRatio - truth.leftRatio) < 0.03, "L/R ${flat.centering.leftRatio} vs ${truth.leftRatio}")
        assertTrue(abs(flat.centering.topRatio - truth.topRatio) < 0.03, "T/B ${flat.centering.topRatio} vs ${truth.topRatio}")
        // ...and closer to it than measuring the angled photo as it is.
        val raw = grader.grade(angled, straighten = false).centering
        val errFlat = abs(flat.centering.topRatio - truth.topRatio) + abs(flat.centering.leftRatio - truth.leftRatio)
        val errRaw = abs(raw.topRatio - truth.topRatio) + abs(raw.leftRatio - truth.leftRatio)
        assertTrue(errFlat < errRaw, "flattened error $errFlat should beat unflattened $errRaw")
    }
}
