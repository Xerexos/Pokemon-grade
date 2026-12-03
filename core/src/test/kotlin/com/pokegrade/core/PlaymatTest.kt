package com.pokegrade.core

import com.pokegrade.core.grading.CardGrader
import com.pokegrade.core.image.RgbImage
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A busy, colourful playmat: overlapping hard-edged shapes over wavy artwork. */
object Playmat {
    fun draw(w: Int, h: Int, seed: Int, zones: Boolean = false): IntArray {
        val rnd = Random(seed)
        val px = IntArray(w * h)
        val f1 = rnd.nextDouble(8.0, 20.0); val f2 = rnd.nextDouble(10.0, 30.0); val f3 = rnd.nextDouble(15.0, 40.0)
        for (y in 0 until h) for (x in 0 until w) {
            val r = 120 + 100 * sin(x / f1 + y / f3)
            val g = 110 + 90 * cos(y / f2 - x / 37.0)
            val b = 120 + 100 * sin((x - y) / f3)
            px[y * w + x] = RgbImage.rgb(r.toInt().coerceIn(0, 255), g.toInt().coerceIn(0, 255), b.toInt().coerceIn(0, 255))
        }
        repeat(160) {
            val c = RgbImage.rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            val cx = rnd.nextInt(w); val cy = rnd.nextInt(h); val s = rnd.nextInt(10, 90)
            val circle = rnd.nextBoolean()
            for (y in maxOf(0, cy - s) until minOf(h, cy + s)) for (x in maxOf(0, cx - s) until minOf(w, cx + s)) {
                if (!circle || (x - cx) * (x - cx) + (y - cy) * (y - cy) < s * s) px[y * w + x] = c
            }
        }
        // Thin lines, like printed linework.
        repeat(60) {
            val c = RgbImage.rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            val x0 = rnd.nextInt(w); val y0 = rnd.nextInt(h); val a = rnd.nextDouble(0.0, Math.PI)
            for (t in 0 until 400) {
                val x = (x0 + t * cos(a)).toInt(); val y = (y0 + t * sin(a)).toInt()
                if (x in 0 until w && y in 0 until h) px[y * w + x] = c
            }
        }
        if (zones) {
            // Playmat zone markings: long straight bright lines across the mat.
            val line = RgbImage.rgb(235, 235, 235)
            repeat(3) {
                val x0 = rnd.nextInt(w); val y0 = rnd.nextInt(h); val t = rnd.nextInt(3, 8)
                for (y in 0 until h) for (x in x0 until minOf(w, x0 + t)) px[y * w + x] = line
                for (x in 0 until w) for (y in y0 until minOf(h, y0 + t)) px[y * w + x] = line
            }
        }
        return px
    }

    /** The synthetic card at ([ox], [oy]) on a playmat; returns the photo. */
    fun withCard(
        seed: Int, ox: Int = 170, oy: Int = 140, w: Int = 1000, h: Int = 1200, text: Boolean = true, zones: Boolean = false,
        /** The card (not the mat) turned this many degrees clockwise about its centre. */
        tilt: Double = 0.0,
    ): RgbImage {
        val card = SyntheticCard.draw(text = text, seed = seed).rotate(tilt)
        val px = draw(w, h, seed, zones)
        for (y in 0 until card.height) for (x in 0 until card.width) {
            val p = card.argb(x, y)
            if (p != SyntheticCard.TABLE && x + ox - 80 in 0 until w && y + oy - 80 in 0 until h) px[(y + oy - 80) * w + (x + ox - 80)] = p
        }
        return RgbImage(w, h, px)
    }
}

class PlaymatTest {
    private val grader = CardGrader()
    private val positions = listOf(170 to 140, 120 to 200, 250 to 100, 200 to 250, 300 to 280, 60 to 60)

    /** Grades 30 playmat photos; returns (found and reliable, wrong but reported as reliable). */
    private fun run(zones: Boolean): Pair<Int, Int> {
        var found = 0; var wrongButReliable = 0
        for (seed in 1..30) {
            val (ox, oy) = positions[seed % positions.size]
            val r = grader.grade(Playmat.withCard(seed, ox, oy, zones = zones))
            val b = r.bounds
            val ok = abs(b.left - ox) <= 5 && abs(b.top - oy) <= 5 && abs(b.width - 630) <= 10 && abs(b.height - 879) <= 10
            if (ok && r.reliable) found++
            if (!ok && r.reliable) wrongButReliable++
            if (!ok || !r.reliable) println("playmat zones=$zones seed=$seed: ok=$ok tilt=${r.tiltDegrees} bounds=$b reliable=${r.reliable} ${r.reliabilityIssues}")
        }
        println("playmat zones=$zones: found $found / 30, wrong but reliable $wrongButReliable")
        return found to wrongButReliable
    }

    @Test
    fun findsCardOnBusyPlaymats() {
        val (found, wrong) = run(zones = false)
        assertTrue(found >= 29, "found $found / 30")
        assertEquals(0, wrong)
    }

    @Test
    fun findsCardOnPlaymatsWithZoneLines() {
        val (found, wrong) = run(zones = true)
        assertTrue(found >= 28, "found $found / 30")
        assertEquals(0, wrong)
    }

    @Test
    fun busyMatIsNotMistakenForACutOffCard() {
        val img = Playmat.withCard(3)
        val b = grader.grade(img).bounds
        assertTrue(grader.insideTexture(img, b).all { it < CardGrader.PLAIN_BORDER })
        assertTrue(grader.outsideTexture(img, b).count { it >= CardGrader.BUSY_OUTSIDE } >= 2)
        assertTrue(grader.grade(img).reliable)
    }

    /** Where the centre of a card at ([ox], [oy]) ends up after the photo is turned upright by [t] degrees. */
    private fun centreAfter(ox: Int, oy: Int, t: Double, w: Int = 1000, h: Int = 1200): Pair<Double, Double> {
        val px = ox + 315.0 - w / 2.0; val py = oy + 439.5 - h / 2.0
        val a = Math.toRadians(t)
        return (w / 2.0 + cos(a) * px - sin(a) * py) to (h / 2.0 + sin(a) * px + cos(a) * py)
    }

    @Test
    fun straightensTiltedCardsOnPlaymats() {
        var found = 0; var wrongButReliable = 0; var n = 0
        for (tilt in listOf(-5.0, -3.0, -2.0, 2.0, 3.0, 5.0)) for (seed in 1..6) {
            n++
            val zones = seed % 2 == 0
            val r = grader.grade(Playmat.withCard(seed, 190, 170, zones = zones, tilt = tilt))
            val b = r.bounds
            val (cx, cy) = centreAfter(190, 170, r.tiltDegrees)
            val ok = abs(r.tiltDegrees + tilt) <= 0.5 && abs(b.width - 630) <= 12 && abs(b.height - 879) <= 14 &&
                hypot((b.left + b.right) / 2.0 - cx, (b.top + b.bottom) / 2.0 - cy) <= 8
            if (ok && r.reliable) found++
            if (!ok && r.reliable) wrongButReliable++
            if (!ok || !r.reliable) println("tilt $tilt seed $seed zones=$zones: est=${r.tiltDegrees} bounds=$b reliable=${r.reliable} ${r.reliabilityIssues}")
        }
        println("tilted on playmats: found $found / $n, wrong but reliable $wrongButReliable")
        assertTrue(found >= n - 2, "found $found / $n")
        assertEquals(0, wrongButReliable)
    }

    @Test
    fun tiltedCardOnPlainTableGradesLikeAStraightOne() {
        for (tilt in listOf(-4.0, 2.0)) {
            val r = grader.grade(SyntheticCard.draw(text = true).rotate(tilt))
            println("plain tilt $tilt: est=${r.tiltDegrees} overall=${r.overall} ${r.subGrades} ${r.bounds}")
            assertTrue(abs(r.tiltDegrees + tilt) <= 0.5, "estimated ${r.tiltDegrees}")
            assertTrue(r.reliable && r.overall >= 9.0, "overall ${r.overall}")
        }
    }

    @Test
    fun straightCardIsNotTurned() {
        assertEquals(0.0, grader.grade(SyntheticCard.draw(text = true)).tiltDegrees)
        for (seed in 1..4) assertEquals(0.0, grader.grade(Playmat.withCard(seed, zones = seed % 2 == 0)).tiltDegrees)
    }
}
