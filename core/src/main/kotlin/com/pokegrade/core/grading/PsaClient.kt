package com.pokegrade.core.grading

import com.pokegrade.core.catalog.Http
import com.pokegrade.core.catalog.TcgApiException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/** A slab's cert number and company, read from its barcode or QR code. */
@Serializable
data class SlabCode(val company: String?, val cert: String)

object SlabCodeParser {
    /** Hosts in graders' QR links. */
    private val HOSTS = listOf(
        "psacard.com" to "PSA", "cgccards.com" to "CGC", "cgccomics.com" to "CGC", "beckett.com" to "BGS",
        "gosgc.com" to "SGC", "taggrading.com" to "TAG", "acegrading.com" to "ACE",
    )

    /**
     * PSA labels carry the cert number as a barcode; newer labels and other graders
     * use a QR link such as "https://www.psacard.com/cert/12345678".
     */
    fun parse(raw: String): SlabCode? {
        val text = raw.trim()
        val company = HOSTS.firstOrNull { text.contains(it.first, ignoreCase = true) }?.second
        if (company != null) {
            // Take the longest run of digits (the cert) from the link.
            val cert = Regex("""\d{6,12}""").findAll(text).map { it.value }.maxByOrNull { it.length }
                ?: Regex("""[A-Z0-9]{6,20}""").findAll(text.substringAfterLast('/').uppercase()).map { it.value }.firstOrNull()
                ?: return null
            return SlabCode(company, cert)
        }
        // A bare barcode: digits only (PSA certs are 8-10 digits).
        val digits = text.filter { it.isDigit() }
        return if (digits.length in 7..12 && digits.length >= text.length - 2) SlabCode(null, digits) else null
    }
}

/** What PSA's database says about a cert. */
@Serializable
data class PsaCert(
    val cert: String,
    val found: Boolean,
    val grade: Double? = null,
    val cardGrade: String? = null,
    val year: String? = null,
    val brand: String? = null,
    val subject: String? = null,
    val cardNumber: String? = null,
    val variety: String? = null,
    val specId: Long? = null,
    /** Copies PSA has graded at this grade, and at higher grades. */
    val population: Int? = null,
    val populationHigher: Int? = null,
    /** Full population by grade ("10" -> 1234), when fetched. */
    val popByGrade: Map<String, Int> = emptyMap(),
    val popTotal: Int? = null,
) {
    val description: String
        get() = listOfNotNull(year, brand, subject, cardNumber?.let { "#$it" }, variety).joinToString(" ")
}

class PsaQuotaException(message: String) : RuntimeException(message)

/**
 * PSA cert lookups. Uses PSA's current Cert API (api.collectors.com, a key from
 * developer.collectors.com sent as `x-api-key`), which returns the cert and its
 * population in one call. Tokens from the older psacard.com public API still
 * work through the old address while PSA keeps it running. The free tier
 * allows 25 calls a day.
 */
class PsaClient(
    private val key: String,
    private val base: String = "https://api.psacard.com/publicapi",
    private val v1Base: String = "https://api.collectors.com",
) {
    private val json = Json { ignoreUnknownKeys = true }

    fun cert(number: String, withPopulation: Boolean = true): PsaCert {
        val n = number.filter { it.isLetterOrDigit() }
        // The new API first; a key it doesn't know may be an old-API token.
        try {
            val sections = if (withPopulation) "?sections=pop" else ""
            val body = callV1("/v1/developer/certificate/$n$sections") ?: return PsaCert(n, found = false)
            return parseCertV1(n, json.parseToJsonElement(body))
        } catch (e: KeyRejected) {
            // fall through to the old API
        }
        val body = call("/cert/GetByCertNumber/$n") ?: return PsaCert(number, found = false)
        val cert = parseCert(number, json.parseToJsonElement(body))
        if (!withPopulation || cert.specId == null) return cert
        val pop = runCatching { call("/pop/GetPSASpecPopulation/${cert.specId}") }.getOrNull() ?: return cert
        return runCatching { withPopulation(cert, json.parseToJsonElement(pop)) }.getOrDefault(cert)
    }

    private class KeyRejected : RuntimeException()

    private fun callV1(path: String): String? = try {
        Http.get(v1Base + path, mapOf("x-api-key" to key, "Accept" to "application/json"), attempts = 2)
    } catch (e: TcgApiException) {
        val m = e.message.orEmpty()
        when {
            "429" in m || "quota" in m.lowercase() -> throw PsaQuotaException(QUOTA)
            "HTTP 401" in m || "HTTP 403" in m -> throw KeyRejected()
            "HTTP 404" in m || "HTTP 400" in m -> null
            else -> throw e
        }
    }

    private fun call(path: String): String? = try {
        Http.get(base + path, mapOf("Authorization" to "bearer $key"), attempts = 2)
    } catch (e: TcgApiException) {
        val m = e.message.orEmpty()
        when {
            "429" in m || "quota" in m.lowercase() -> throw PsaQuotaException(QUOTA)
            "approved customers" in m.lowercase() -> throw PsaQuotaException(
                "PSA hasn't approved this account for API access yet. Ask PSA to enable it (collectors-apis@collectors.com).",
            )
            "401" in m || "403" in m || "HTTP 500" in m -> throw PsaQuotaException(
                "PSA didn't accept the key. Get an API key at developer.collectors.com and enter it in Settings.",
            )
            "404" in m || "400" in m -> null
            else -> throw e
        }
    }

    companion object {
        private const val QUOTA = "PSA's daily limit (25 lookups on the free plan) is used up. Try again tomorrow."

        /**
         * A response from the current Cert API (/v1/developer/certificate/{cert}):
         * grade, card details and, with sections=pop, the population by grade.
         */
        fun parseCertV1(number: String, e: JsonElement): PsaCert {
            val o = e as? JsonObject ?: return PsaCert(number, found = false)
            fun JsonObject.s(k: String) = (this[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
            fun JsonObject.n(k: String) = (this[k] as? JsonPrimitive)?.doubleOrNull
            fun JsonObject.obj(k: String) = this[k] as? JsonObject
            if (o.s("number") == null && o.obj("specDetails") == null) return PsaCert(number, found = false)
            val spec = o.obj("specDetails")
            val category = spec?.obj("categoryDetails")
            val subject = (spec?.get("subjectDetails") as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? JsonObject)?.s("name") }?.joinToString(" / ")?.takeIf { it.isNotBlank() }
            val grade = o.n("gradeValue")?.takeIf { it in 1.0..10.0 }
            val gradeText = listOfNotNull(o.s("gradeShortDescription"), grade?.let(GraderScales::fmt)).joinToString(" ")
                .ifBlank { o.s("gradeLongDescription") ?: "" }.takeIf { it.isNotBlank() }
            val pop = o.obj("populationDetails")
            val byGrade = pop?.entries?.mapNotNull { (k, v) ->
                val m = Regex("""^grade(\d{1,2})(_5)?$""").find(k) ?: return@mapNotNull null
                val label = m.groupValues[1] + if (m.groupValues[2].isNotEmpty()) ".5" else ""
                (v as? JsonPrimitive)?.doubleOrNull?.toInt()?.let { label to it }
            }?.sortedByDescending { it.first.toDouble() }?.toMap().orEmpty()
            val atGrade = grade?.let { byGrade[GraderScales.fmt(it)] }
            val higher = grade?.let { g -> byGrade.filterKeys { it.toDouble() > g }.values.sum() }
            return PsaCert(
                cert = o.s("number") ?: number,
                found = true,
                grade = grade,
                cardGrade = gradeText,
                year = category?.s("yearIssued"),
                brand = category?.s("setName") ?: category?.s("publisher"),
                subject = subject,
                cardNumber = spec?.s("itemNumber"),
                specId = spec?.n("id")?.toLong(),
                population = atGrade,
                populationHigher = if (byGrade.isEmpty()) null else higher,
                popByGrade = byGrade,
                popTotal = pop?.n("sumTotal")?.toInt(),
            )
        }

        /** "GEM MT 10" -> 10.0, "NM-MT 8" -> 8.0, "AUTHENTIC" -> null. */
        fun gradeNumber(cardGrade: String?): Double? =
            cardGrade?.let { Regex("""(\d{1,2}(?:\.5)?)\s*$""").find(it.trim())?.groupValues?.get(1)?.toDoubleOrNull() }
                ?.takeIf { it in 1.0..10.0 }

        fun parseCert(number: String, e: JsonElement): PsaCert {
            val psa = (e as? JsonObject)?.get("PSACert") as? JsonObject ?: return PsaCert(number, found = false)
            fun s(k: String) = (psa[k] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() && it != "null" }
            fun n(k: String) = (psa[k] as? JsonPrimitive)?.doubleOrNull
            return PsaCert(
                cert = s("CertNumber") ?: number,
                found = true,
                grade = gradeNumber(s("CardGrade")),
                cardGrade = s("CardGrade"),
                year = s("Year"),
                brand = s("Brand"),
                subject = s("Subject"),
                cardNumber = s("CardNumber"),
                variety = s("Variety"),
                specId = n("SpecID")?.toLong(),
                population = n("TotalPopulation")?.toInt(),
                populationHigher = n("PopulationHigher")?.toInt(),
            )
        }

        /** Adds the by-grade breakdown from GetPSASpecPopulation ("PSAPop": {"Grade10": 123, ...}). */
        fun withPopulation(cert: PsaCert, e: JsonElement): PsaCert {
            val pop = (e as? JsonObject)?.get("PSAPop") as? JsonObject ?: return cert
            val byGrade = pop.entries.mapNotNull { (k, v) ->
                val m = Regex("""^Grade(\d{1,2})(_5)?$""").find(k) ?: return@mapNotNull null
                val label = m.groupValues[1] + if (m.groupValues[2].isNotEmpty()) ".5" else ""
                (v as? JsonPrimitive)?.doubleOrNull?.toInt()?.let { label to it }
            }.sortedByDescending { it.first.toDouble() }.toMap()
            val total = (pop["Total"] as? JsonPrimitive)?.doubleOrNull?.toInt()
            return cert.copy(popByGrade = byGrade, popTotal = total)
        }
    }
}
