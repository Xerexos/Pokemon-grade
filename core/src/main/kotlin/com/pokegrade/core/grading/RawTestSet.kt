package com.pokegrade.core.grading

import kotlinx.serialization.Serializable

/** The grade a card really got, entered when it comes back from the grading company. */
@Serializable
data class RealGrade(
    /** Company code, e.g. "PSA" (see [Grader]). */
    val company: String,
    val grade: Double,
    val cert: String? = null,
    val enteredAt: Long = 0,
)

/**
 * Raw cards photographed before they were sent for grading, then matched
 * with their real grades: the fairest accuracy test, since the app sees the
 * same raw card the grader did (no slab plastic or glare).
 */
object RawTestSet {

    /** One tracked card. [photo] is the photo's file name in an export. */
    data class Entry(
        val photo: String?,
        val name: String,
        val set: String?,
        val number: String?,
        val prediction: GradePrediction?,
        val real: RealGrade?,
    )

    /** Accuracy over the cards that have a real grade, or null when none have one yet. */
    fun accuracy(entries: List<Entry>): GradeAccuracy? {
        val done = entries.filter { it.real != null }
        if (done.isEmpty()) return null
        return GradeAccuracy.of(done.map { GradedSample(it.name, it.real!!.grade, null, it.prediction) })
    }

    /**
     * labels.csv for an export. The first two columns are what
     * `tools grades <dir> --raw` reads (photo file, real grade); the rest is for people.
     * Cards without a real grade or a photo are left out.
     */
    fun labelsCsv(entries: List<Entry>): String = buildString {
        appendLine("file,grade,company,cert,app,app_low,app_high,app_reliable,name,set,number")
        entries.filter { it.real != null && it.photo != null }.forEach { e ->
            val p = e.prediction
            appendLine(listOf(
                e.photo!!, GraderScales.fmt(e.real!!.grade), e.real.company, e.real.cert.orEmpty(),
                p?.overall?.toString().orEmpty(), p?.low?.toString().orEmpty(), p?.high?.toString().orEmpty(),
                p?.reliable?.toString().orEmpty(), e.name, e.set.orEmpty(), e.number.orEmpty(),
            ).joinToString(",") { csv(it) })
        }
    }

    /**
     * Reads a grade typed by the user: 1 to 10 in half steps ("9", "8.5", "10").
     * Accepts a comma as the decimal mark. Null if it isn't a valid grade.
     */
    fun parseGrade(text: String): Double? {
        val v = text.trim().replace(',', '.').toDoubleOrNull() ?: return null
        if (v < 1.0 || v > 10.0 || (v * 2) % 1.0 != 0.0) return null
        return v
    }

    private fun csv(s: String) =
        if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
}
