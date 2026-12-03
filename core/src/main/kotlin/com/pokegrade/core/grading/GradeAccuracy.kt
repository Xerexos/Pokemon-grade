package com.pokegrade.core.grading

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One photo in an accuracy test: the real grade and what the app said. */
data class GradedSample(
    val name: String,
    /** Grade on the slab (from the grading company). */
    val truth: Double,
    /** The full result, when the photo was graded just now. */
    val result: GradeResult?,
    /** What the app said; taken from [result] unless given (e.g. a grade stored earlier). */
    val prediction: GradePrediction? = result?.toPrediction(),
) {
    val gradable get() = prediction?.reliable == true
}

/**
 * How well the app's grades match professional grades, measured the way
 * reviewers test grading apps: exact after rounding, within half a grade,
 * within one grade, and how often the app's "likely range" holds the real grade.
 */
data class GradeAccuracy(
    val photos: Int,
    val gradable: Int,
    val meanAbsError: Double,
    val bias: Double,
    val exact: Double,
    val withinHalf: Double,
    val withinOne: Double,
    val withinTwo: Double,
    val rangeHit: Double,
    /** Pearson correlation between app and real grades (0 = no signal, 1 = perfect). */
    val correlation: Double,
    val byGrade: List<ByGrade>,
    /** Rows: real grade 1..10, columns: app grade rounded 1..10. */
    val confusion: Array<IntArray>,
) {
    data class ByGrade(
        val grade: Double, val n: Int, val appAverage: Double, val withinOne: Double,
        val centering: Double, val corners: Double, val edges: Double, val surface: Double,
    )

    fun toMarkdown(title: String = "Grading accuracy"): String = buildString {
        fun pct(v: Double) = "${(v * 100).roundToInt()}%"
        appendLine("## $title")
        appendLine()
        appendLine("$photos photos, **$gradable gradable** (${photos - gradable} rejected as unreliable).")
        appendLine()
        appendLine("| Measure | Result |")
        appendLine("|---|---|")
        appendLine("| Exact grade (app rounded to the nearest whole grade) | ${pct(exact)} |")
        appendLine("| Within 0.5 grade | ${pct(withinHalf)} |")
        appendLine("| **Within 1 grade** | **${pct(withinOne)}** |")
        appendLine("| Within 2 grades | ${pct(withinTwo)} |")
        appendLine("| Real grade inside the app's likely range | ${pct(rangeHit)} |")
        appendLine("| Average error | %.2f grades |".format(meanAbsError))
        appendLine("| Bias | %+.2f (positive = app grades too high) |".format(bias))
        appendLine("| Correlation with real grades | %.2f |".format(correlation))
        appendLine()
        appendLine("### By real grade")
        appendLine()
        appendLine("| Real | Photos | App average | Within 1 | Centering | Corners | Edges | Surface |")
        appendLine("|---|---|---|---|---|---|---|---|")
        byGrade.forEach { g ->
            fun f1(v: Double) = "%.1f".format(v)
            appendLine("| ${GraderScales.fmt(g.grade)} | ${g.n} | ${f1(g.appAverage)} | ${pct(g.withinOne)} | " +
                "${f1(g.centering)} | ${f1(g.corners)} | ${f1(g.edges)} | ${f1(g.surface)} |")
        }
        appendLine()
        appendLine("### Real grade (rows) vs app grade (columns)")
        appendLine()
        appendLine("| | " + (1..10).joinToString(" | ") + " |")
        appendLine("|---|" + "---|".repeat(10))
        for (r in 10 downTo 1) {
            val row = confusion[r - 1]
            if (row.sum() == 0) continue
            appendLine("| **$r** | " + row.joinToString(" | ") { if (it == 0) "·" else it.toString() } + " |")
        }
    }

    companion object {
        fun of(samples: List<GradedSample>): GradeAccuracy {
            val ok = samples.filter { it.gradable }
            val confusion = Array(10) { IntArray(10) }
            if (ok.isEmpty()) {
                return GradeAccuracy(samples.size, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, emptyList(), confusion)
            }
            val app = ok.map { it.prediction!!.overall }
            val truth = ok.map { it.truth }
            val err = app.zip(truth) { a, t -> a - t }
            fun share(p: (Int) -> Boolean) = ok.indices.count(p).toDouble() / ok.size
            ok.forEach { s ->
                val r = floor(s.truth).toInt().coerceIn(1, 10)
                val a = s.prediction!!.overall.roundToInt().coerceIn(1, 10)
                confusion[r - 1][a - 1]++
            }
            val byGrade = ok.groupBy { it.truth }.toSortedMap(compareByDescending { it }).map { (g, rs) ->
                val sub = rs.map { it.prediction!!.subGrades }
                ByGrade(
                    g, rs.size, rs.map { it.prediction!!.overall }.average(),
                    rs.count { abs(it.prediction!!.overall - g) <= 1.0 }.toDouble() / rs.size,
                    sub.map { it.centering }.average(), sub.map { it.corners }.average(),
                    sub.map { it.edges }.average(), sub.map { it.surface }.average(),
                )
            }
            return GradeAccuracy(
                photos = samples.size,
                gradable = ok.size,
                meanAbsError = err.map(::abs).average(),
                bias = err.average(),
                // Half grades (BGS 9.5) are compared to the nearest half grade.
                exact = share { i -> roundTo(app[i], truth[i]) == truth[i] },
                withinHalf = share { i -> abs(err[i]) <= 0.5 },
                withinOne = share { i -> abs(err[i]) <= 1.0 },
                withinTwo = share { i -> abs(err[i]) <= 2.0 },
                rangeHit = share { i ->
                    val p = ok[i].prediction!!
                    truth[i] in p.low..p.high
                },
                correlation = pearson(app, truth),
                byGrade = byGrade,
                confusion = confusion,
            )
        }

        private fun roundTo(app: Double, truth: Double): Double =
            if (truth % 1.0 == 0.0) app.roundToInt().toDouble() else (app * 2).roundToInt() / 2.0

        private fun pearson(x: List<Double>, y: List<Double>): Double {
            if (x.size < 3) return 0.0
            val mx = x.average(); val my = y.average()
            var sxy = 0.0; var sxx = 0.0; var syy = 0.0
            for (i in x.indices) {
                sxy += (x[i] - mx) * (y[i] - my); sxx += (x[i] - mx) * (x[i] - mx); syy += (y[i] - my) * (y[i] - my)
            }
            return if (sxx == 0.0 || syy == 0.0) 0.0 else sxy / sqrt(sxx * syy)
        }
    }
}
