package com.pokegrade.app.data

import android.content.Context
import com.pokegrade.core.auth.BackFeatures
import com.pokegrade.core.pricing.GradingFee
import com.pokegrade.core.pricing.GradingFees
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** API key, preferences and the user's reference back, stored privately on the device. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("pokegrade", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    var anthropicApiKey: String
        get() = prefs.getString(KEY_ANTHROPIC, "").orEmpty()
        set(v) = prefs.edit().putString(KEY_ANTHROPIC, v.trim()).apply()

    /** Run the AI second opinion automatically after every scan. */
    var autoAi: Boolean
        get() = prefs.getBoolean(KEY_AUTO_AI, false)
        set(v) = prefs.edit().putBoolean(KEY_AUTO_AI, v).apply()

    /** Measurements from the back of a card the user knows is genuine. */
    var referenceBack: BackFeatures?
        get() = prefs.getString(KEY_REF_BACK, null)?.let {
            runCatching { json.decodeFromString(BackFeatures.serializer(), it) }.getOrNull()
        }
        set(v) = prefs.edit().apply {
            if (v == null) remove(KEY_REF_BACK) else putString(KEY_REF_BACK, json.encodeToString(BackFeatures.serializer(), v))
        }.apply()

    val hasAi get() = anthropicApiKey.isNotBlank()

    /** PSA public API access token (free from psacard.com/publicapi). */
    var psaToken: String
        get() = prefs.getString(KEY_PSA, "").orEmpty()
        set(v) = prefs.edit().putString(KEY_PSA, v.trim()).apply()

    /** Certs already looked up, so re-scans don't use PSA's 100-a-day limit. */
    fun cachedPsa(cert: String): com.pokegrade.core.grading.PsaCert? =
        prefs.getString("psa_$cert", null)?.let {
            runCatching { json.decodeFromString(com.pokegrade.core.grading.PsaCert.serializer(), it) }.getOrNull()
        }

    fun cachePsa(c: com.pokegrade.core.grading.PsaCert) =
        prefs.edit().putString("psa_${c.cert}", json.encodeToString(com.pokegrade.core.grading.PsaCert.serializer(), c)).apply()

    /** Version of the privacy policy the user accepted (0 = none). */
    var acceptedPolicyVersion: Int
        get() = prefs.getInt(KEY_POLICY, 0)
        set(v) = prefs.edit().putInt(KEY_POLICY, v).apply()

    /** User opted in to uploading labelled scans. */
    var shareScans: Boolean
        get() = prefs.getBoolean(KEY_SHARE, false)
        set(v) = prefs.edit().putBoolean(KEY_SHARE, v).apply()

    /** Per-company grading fees; starts from the built-in table, editable by the user. */
    var gradingFees: List<GradingFee>
        get() = prefs.getString(KEY_FEES, null)?.let {
            runCatching { json.decodeFromString(ListSerializer(GradingFee.serializer()), it) }.getOrNull()
        } ?: GradingFees.DEFAULTS
        set(v) = prefs.edit().putString(KEY_FEES, json.encodeToString(ListSerializer(GradingFee.serializer()), v)).apply()

    /** Return shipping + insurance share per card, USD. */
    var shippingPerCard: Double
        get() = cents(prefs.getFloat(KEY_SHIP, 10f))
        set(v) = prefs.edit().putFloat(KEY_SHIP, v.toFloat()).apply()

    /** Marketplace + payment fees when selling (eBay is about 13%). */
    var sellingFeePercent: Double
        get() = cents(prefs.getFloat(KEY_SELL, 13f))
        set(v) = prefs.edit().putFloat(KEY_SELL, v.toFloat()).apply()

    /** Saved as a float, so 4.99 reads back as 4.98999…; round to the cent. */
    private fun cents(v: Float): Double = Math.round(v.toDouble() * 100) / 100.0

    fun resetGradingFees() = prefs.edit().remove(KEY_FEES).apply()

    private companion object {
        const val KEY_ANTHROPIC = "anthropic_key"
        const val KEY_AUTO_AI = "auto_ai"
        const val KEY_REF_BACK = "reference_back"
        const val KEY_POLICY = "policy_version"
        const val KEY_SHARE = "share_scans"
        const val KEY_FEES = "grading_fees"
        const val KEY_PSA = "psa_token"
        const val KEY_SHIP = "shipping_per_card"
        const val KEY_SELL = "selling_fee_percent"
    }
}
