package com.pokegrade.core.grading

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Settings that ship next to the trained grading model (grade_model.json),
 * written by tools/model/train_grade_model.py.
 */
@Serializable
data class GradeModelInfo(
    val version: Int = 1,
    /** Model input size in pixels; the card crop is resized to this. */
    @SerialName("input_width") val inputWidth: Int,
    @SerialName("input_height") val inputHeight: Int,
    /** The grade each output stands for, e.g. 1..10. */
    val grades: List<Double>,
    /** Share of the final grade that comes from the model (the rest from the measurements). */
    @SerialName("blend_weight") val blendWeight: Double,
    val built: String = "",
    /** Short description of the training data, shown in the app. */
    @SerialName("trained_on") val trainedOn: String = "",
    /** Test-set results, as written by the trainer. */
    val test: Map<String, Double> = emptyMap(),
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        fun parse(text: String): GradeModelInfo = json.decodeFromString(serializer(), text)
    }
}

/** The model's answer for one card: a probability for each grade. */
class ModelGrade(val grades: List<Double>, probabilities: FloatArray) {
    val p: DoubleArray = run {
        require(probabilities.size == grades.size) { "model gives ${probabilities.size} outputs, expected ${grades.size}" }
        val sum = probabilities.sumOf { it.toDouble().coerceAtLeast(0.0) }.takeIf { it > 0 } ?: 1.0
        DoubleArray(grades.size) { probabilities[it].toDouble().coerceAtLeast(0.0) / sum }
    }

    /** Expected grade (probability-weighted average). */
    val expected: Double get() = grades.indices.sumOf { grades[it] * p[it] }

    /** Grade below which [q] of the probability lies. */
    fun quantile(q: Double): Double {
        var acc = 0.0
        for (i in grades.indices) {
            acc += p[i]
            if (acc >= q) return grades[i]
        }
        return grades.last()
    }

    val low get() = quantile(0.15)
    val high get() = quantile(0.85)
}

object GradeModelBlend {
    /**
     * Mix the trained model's grade into a measured grade. Subgrades stay as
     * measured (the model is only trained on the overall grade); the overall
     * grade and the likely range move towards the model's by [GradeModelInfo.blendWeight].
     * Unreliable photos are left alone: the model saw a bad crop too.
     */
    fun apply(result: GradeResult, model: ModelGrade, info: GradeModelInfo): GradeResult {
        if (!result.reliable) return result
        val w = info.blendWeight.coerceIn(0.0, 1.0)
        val m = model.expected
        val overall = halfStep(result.overall * (1 - w) + m * w)
        val low = floor(((result.gradeLow ?: result.overall) * (1 - w) + model.low * w) * 2) / 2
        val high = ceil(((result.gradeHigh ?: result.overall) * (1 - w) + model.high * w) * 2) / 2
        val modelRounded = (m * 10).roundToInt() / 10.0
        val notes = result.notes + buildString {
            append("Trained grading model: $modelRounded")
            if (abs(m - result.overall) >= 1.5) append(" (differs from the measurements, ${GraderScales.fmt(result.overall)})")
            append(".")
        }
        return result.copy(
            overall = overall,
            gradeLow = minOf(low, overall).coerceIn(1.0, 10.0),
            gradeHigh = maxOf(high, overall).coerceIn(1.0, 10.0),
            notes = notes,
            modelGrade = modelRounded,
        )
    }

    private fun halfStep(v: Double) = ((v * 2).roundToInt() / 2.0).coerceIn(1.0, 10.0)
}
