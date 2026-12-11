package com.pokegrade.core.image

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.floor

/** A point in picture coordinates (pixels; 0,0 is the top-left corner of the top-left pixel). */
@Serializable
data class Pt(val x: Double, val y: Double)

/**
 * A card photographed at an angle: where its four corners are in the picture,
 * and the upright picture they are flattened into ([width] x [height], with the
 * card filling the rectangle [margin] pixels in from every side).
 */
@Serializable
data class PerspectiveFix(
    val topLeft: Pt,
    val topRight: Pt,
    val bottomRight: Pt,
    val bottomLeft: Pt,
    val width: Int,
    val height: Int,
    val margin: Int,
    /** How far the photo was from straight-on: the largest angle between opposite card edges. */
    val degrees: Double,
) {
    val corners get() = listOf(topLeft, topRight, bottomRight, bottomLeft)

    /** Where the corners land in the flattened picture, same order as [corners]. */
    val target: List<Pt>
        get() = listOf(
            Pt(margin.toDouble(), margin.toDouble()), Pt((width - margin).toDouble(), margin.toDouble()),
            Pt((width - margin).toDouble(), (height - margin).toDouble()), Pt(margin.toDouble(), (height - margin).toDouble()),
        )

    /** The same correction for a copy of the picture scaled by [k] (e.g. the full-resolution photo). */
    fun scaled(k: Double) = PerspectiveFix(
        Pt(topLeft.x * k, topLeft.y * k), Pt(topRight.x * k, topRight.y * k),
        Pt(bottomRight.x * k, bottomRight.y * k), Pt(bottomLeft.x * k, bottomLeft.y * k),
        (width * k).toInt(), (height * k).toInt(), (margin * k).toInt(), degrees,
    )
}

/** A 3x3 projective transform: (x, y) -> ((a x + b y + c) / w, (d x + e y + f) / w), w = g x + h y + 1. */
class Homography(private val m: DoubleArray) {
    fun map(x: Double, y: Double): Pt {
        val w = m[6] * x + m[7] * y + 1.0
        return Pt((m[0] * x + m[1] * y + m[2]) / w, (m[3] * x + m[4] * y + m[5]) / w)
    }

    companion object {
        /** The transform taking each of the 4 points [from] to the matching point in [to]. */
        fun between(from: List<Pt>, to: List<Pt>): Homography {
            require(from.size == 4 && to.size == 4)
            val a = Array(8) { DoubleArray(9) }
            for (i in 0 until 4) {
                val (x, y) = from[i]
                val (u, v) = to[i]
                a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            // Gaussian elimination with partial pivoting.
            for (c in 0 until 8) {
                val p = (c until 8).maxBy { abs(a[it][c]) }
                val t = a[c]; a[c] = a[p]; a[p] = t
                require(abs(a[c][c]) > 1e-12) { "points are degenerate" }
                for (r in 0 until 8) if (r != c) {
                    val f = a[r][c] / a[c][c]
                    if (f != 0.0) for (k in c..8) a[r][k] -= f * a[c][k]
                }
            }
            return Homography(DoubleArray(8) { a[it][8] / a[it][it] })
        }
    }
}

/**
 * The picture flattened by [fix]: the card's corners go to an upright
 * rectangle. Pixels are sampled bilinearly, and positions outside the picture
 * repeat its nearest edge, like Android's `Matrix.setPolyToPoly` drawn with a
 * clamped, filtered bitmap shader (what the app uses at full resolution).
 */
fun RgbImage.warp(fix: PerspectiveFix): RgbImage =
    warp(Homography.between(fix.target, fix.corners), fix.width, fix.height)

/** [outW] x [outH] picture whose pixel (x, y) comes from [toSource] (x, y) in this one. */
fun RgbImage.warp(toSource: Homography, outW: Int, outH: Int): RgbImage {
    val out = IntArray(outW * outH)
    for (y in 0 until outH) for (x in 0 until outW) {
        val s = toSource.map(x + 0.5, y + 0.5)
        out[y * outW + x] = sample(s.x - 0.5, s.y - 0.5)
    }
    return RgbImage(outW, outH, out)
}

private fun RgbImage.sample(fx: Double, fy: Double): Int {
    val x0 = floor(fx).toInt(); val y0 = floor(fy).toInt()
    val tx = fx - x0; val ty = fy - y0
    fun px(x: Int, y: Int) = pixels[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]
    val a = px(x0, y0); val b = px(x0 + 1, y0); val c = px(x0, y0 + 1); val d = px(x0 + 1, y0 + 1)
    fun ch(shift: Int): Int {
        fun v(p: Int) = (p shr shift) and 0xFF
        val top = v(a) + (v(b) - v(a)) * tx
        val bottom = v(c) + (v(d) - v(c)) * tx
        return kotlin.math.round(top + (bottom - top) * ty).toInt().coerceIn(0, 255)
    }
    return RgbImage.rgb(ch(16), ch(8), ch(0))
}
