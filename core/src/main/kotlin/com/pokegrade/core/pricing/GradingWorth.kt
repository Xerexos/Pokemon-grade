package com.pokegrade.core.pricing

import com.pokegrade.core.catalog.TcgCard
import com.pokegrade.core.grading.Grader
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max

/** One company's cheapest per-card fee, editable in the app. */
@Serializable
data class GradingFee(
    val grader: String,
    val feeUsd: Double,
    /** Most a card may be worth for this tier; above it you'd need a pricier tier. */
    val maxValueUsd: Double? = null,
    val note: String = "",
    /** False when we couldn't find a published price and this is a guess. */
    val confirmed: Boolean = true,
)

object GradingFees {
    /** Cheapest published tiers as of November 2026. Prices change often: users can edit them. */
    const val AS_OF = "Nov 2026"

    val DEFAULTS = listOf(
        GradingFee("PSA", 39.99, 499.0, "Value tier (reopened Oct 2026)"),
        GradingFee("BGS", 20.0, null, "Economy"),
        GradingFee("CGC", 20.0, 1000.0, "Economy ($17 bulk needs 25 cards)"),
        GradingFee("SGC", 50.0, 1500.0, "Standard (raised Sep 2026)"),
        GradingFee("TAG", 29.95, 250.0, "Value (10-card minimum)"),
        GradingFee("ACE", 16.0, null, "About £12", confirmed = false),
        GradingFee("DSG", 20.0, null, "No published price found", confirmed = false),
    )
}

/** The verdict for one grading company. */
@Serializable
data class GradingWorth(
    val grader: String,
    val fee: GradingFee,
    /** What the card would fetch raw, after selling fees. */
    val rawNetUsd: Double,
    /** Expected sale as a slab over the likely grade range, after selling fees. */
    val gradedNetUsd: Double,
    /** Slab value at the bottom of the range, after selling fees. */
    val worstCaseNetUsd: Double,
    val costUsd: Double,
    /** gradedNet - rawNet - cost. */
    val expectedGainUsd: Double,
    val verdict: Verdict,
    val warning: String? = null,
) {
    enum class Verdict(val label: String) { WORTH_IT("Worth grading"), BORDERLINE("Borderline"), NOT_WORTH_IT("Not worth it") }
}

object GradingWorthCalculator {

    /**
     * @param grade the app's estimate; [low]..[high] its likely range.
     * @param shippingPerCardUsd return shipping/insurance share per card.
     * @param sellingFeeRate marketplace + payment fees (eBay is roughly 13%).
     */
    fun evaluate(
        card: TcgCard,
        grade: Double,
        low: Double,
        high: Double,
        fees: List<GradingFee> = GradingFees.DEFAULTS,
        shippingPerCardUsd: Double = 10.0,
        sellingFeeRate: Double = 0.13,
    ): List<GradingWorth> {
        val raw = PriceEstimator.estimate(card, grade, gradedSlab = false).estimatedValueUsd ?: return emptyList()
        val rawNet = raw * (1 - sellingFeeRate)
        val grades = halfSteps(low, high)
        // Weight grades near the estimate more (triangular).
        val weights = grades.map { g -> max(0.1, 1.0 - abs(g - grade) / max(0.5, high - low)) }
        val wSum = weights.sum()

        return fees.mapNotNull { fee ->
            val grader = Grader.fromCode(fee.grader) ?: return@mapNotNull null
            fun slab(g: Double) = PriceEstimator.estimate(card, g, gradedSlab = true, grader = grader).estimatedValueUsd ?: 0.0
            val expected = grades.indices.sumOf { slab(grades[it]) * weights[it] } / wSum
            val gradedNet = expected * (1 - sellingFeeRate)
            val worstNet = slab(grades.first()) * (1 - sellingFeeRate)
            val cost = fee.feeUsd + shippingPerCardUsd
            val gain = gradedNet - rawNet - cost
            val verdict = when {
                // Worth it if it pays off on average AND the bad case doesn't lose much.
                gain > max(5.0, cost * 0.25) && worstNet - rawNet - cost > -cost * 0.5 -> GradingWorth.Verdict.WORTH_IT
                gain > 0 -> GradingWorth.Verdict.BORDERLINE
                else -> GradingWorth.Verdict.NOT_WORTH_IT
            }
            val warning = fee.maxValueUsd?.takeIf { expected > it }
                ?.let { "Over this tier's $${PriceEstimator.fmt(it)} value limit: a pricier tier would be needed." }
            GradingWorth(fee.grader, fee, round2(rawNet), round2(gradedNet), round2(worstNet), round2(cost), round2(gain), verdict, warning)
        }.sortedByDescending { it.expectedGainUsd }
    }

    private fun halfSteps(low: Double, high: Double): List<Double> {
        val out = mutableListOf<Double>()
        var g = low
        while (g <= high + 1e-9) { out += g; g += 0.5 }
        return out.ifEmpty { listOf(low) }
    }

    private fun round2(v: Double) = Math.round(v * 100) / 100.0
}
