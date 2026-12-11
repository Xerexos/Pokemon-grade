package com.pokegrade.core.grading

import kotlinx.serialization.Serializable

@Serializable
data class CardBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
}

/** Border widths in pixels, from the card's edge to the artwork frame. */
@Serializable
data class BorderWidths(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** An outline set by hand: the card's edges and, optionally, the border widths. */
@Serializable
data class ManualOutline(val bounds: CardBounds, val borders: BorderWidths? = null)

@Serializable
data class Centering(
    /** Share of the horizontal border on the left side, e.g. 0.55 = 55/45. */
    val leftRatio: Double,
    /** Share of the vertical border on the top side. */
    val topRatio: Double,
    val borderLeftPx: Int,
    val borderRightPx: Int,
    val borderTopPx: Int,
    val borderBottomPx: Int,
) {
    fun lrLabel() = ratioLabel(leftRatio)
    fun tbLabel() = ratioLabel(topRatio)

    /** The worse of the two axes, expressed as the larger side, e.g. 0.62 for 62/38. */
    fun worstSkew(): Double = maxOf(skew(leftRatio), skew(topRatio))

    companion object {
        fun skew(r: Double) = maxOf(r, 1 - r)
        fun ratioLabel(r: Double): String {
            val a = Math.round(r * 100).toInt()
            return "$a/${100 - a}"
        }
    }
}

/** Where a flaw was found, as a fraction of the card's width/height (0..1). */
@Serializable
data class Defect(
    val x: Double,
    val y: Double,
    /** "corner", "edge" or "surface". */
    val kind: String,
    /** 0..1, how much of that spot looked worn. */
    val severity: Double,
)

@Serializable
data class SubGrades(
    val centering: Double,
    val corners: Double,
    val edges: Double,
    val surface: Double,
)

@Serializable
data class GradeResult(
    val overall: Double,
    val subGrades: SubGrades,
    val centering: Centering,
    val bounds: CardBounds,
    /** Per-corner wear score 0 (pristine) .. 1 (heavy), order TL, TR, BL, BR. */
    val cornerWear: List<Double>,
    /** Per-edge wear 0..1, order top, right, bottom, left. */
    val edgeWear: List<Double>,
    val surfaceDefectRatio: Double,
    val photoQuality: PhotoQuality,
    val notes: List<String>,
    /** False when the photo can't be graded with any confidence. */
    val reliable: Boolean = true,
    val reliabilityIssues: List<String> = emptyList(),
    /** Spots where wear or marks were found, for drawing on the photo. */
    val defects: List<Defect> = emptyList(),
    /** Likely grade range: wider when the photo or measurements are less certain. */
    val gradeLow: Double? = null,
    val gradeHigh: Double? = null,
    /** True once wear on the card's back has been folded in. */
    val includesBack: Boolean = false,
    /**
     * Degrees the photo was turned (see `RgbImage.rotate`) to set the card upright
     * before measuring; [bounds] and [defects] are in the turned picture. 0 = not turned.
     */
    val tiltDegrees: Double = 0.0,
    /**
     * Set when the photo was taken at an angle and the card was flattened before
     * measuring (after the turn by [tiltDegrees]); [bounds] and [defects] are then
     * in the flattened picture.
     */
    val perspective: com.pokegrade.core.image.PerspectiveFix? = null,
    /** What the trained grading model said on its own, when it was used. */
    val modelGrade: Double? = null,
) {
    /** "8–9", or just "9" when the range is a single grade. */
    fun rangeLabel(): String? {
        val lo = gradeLow ?: return null
        val hi = gradeHigh ?: return null
        fun f(v: Double) = if (v % 1.0 == 0.0) v.toInt().toString() else v.toString()
        return if (lo == hi) f(lo) else "${f(lo)}–${f(hi)}"
    }

    /** PSA-style label for a numeric grade. */
    fun label(): String = gradeLabel(overall)

    /** The parts needed to score this grade against a real one later. */
    fun toPrediction() = GradePrediction(overall, gradeLow ?: overall, gradeHigh ?: overall, subGrades, reliable, includesBack)

    companion object {
        fun gradeLabel(g: Double): String = when {
            g >= 9.75 -> "GEM MINT 10"
            g >= 9.0 -> "MINT 9"
            g >= 8.0 -> "NM-MT 8"
            g >= 7.0 -> "NM 7"
            g >= 6.0 -> "EX-MT 6"
            g >= 5.0 -> "EX 5"
            g >= 4.0 -> "VG-EX 4"
            g >= 3.0 -> "VG 3"
            g >= 2.0 -> "GOOD 2"
            else -> "POOR 1"
        }
    }
}

@Serializable
data class PhotoQuality(
    val sharpness: Double,
    val brightness: Double,
    val glareRatio: Double,
    val cardFillRatio: Double,
    val acceptable: Boolean,
    val problems: List<String>,
)

/** A grade the app gave, kept small enough to store with a card until its real grade comes back. */
@Serializable
data class GradePrediction(
    val overall: Double,
    val low: Double,
    val high: Double,
    val subGrades: SubGrades,
    val reliable: Boolean,
    val includesBack: Boolean = false,
)
