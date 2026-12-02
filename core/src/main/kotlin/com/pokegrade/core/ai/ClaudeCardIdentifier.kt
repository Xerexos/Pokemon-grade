package com.pokegrade.core.ai

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.models.beta.messages.BetaBase64ImageSource
import com.anthropic.models.beta.messages.BetaContentBlockParam
import com.anthropic.models.beta.messages.BetaImageBlockParam
import com.anthropic.models.beta.messages.BetaJsonOutputFormat
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaTextBlockParam
import com.anthropic.models.beta.messages.MessageCreateParams
import com.pokegrade.core.catalog.MtgText
import com.pokegrade.core.catalog.ParsedCardText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Duration

/** What Claude read off the card: enough to look it up in a database. */
@Serializable
data class AiCardId(
    /** "pokemon", "magic" or "other". */
    val game: String,
    /** Name exactly as printed, in the card's own language and script. */
    @SerialName("printed_name") val printedName: String,
    /** The English name of the same card, e.g. "Hisuian Growlithe". */
    @SerialName("english_name") val englishName: String,
    /** TCGdex language code: en, ja, ko, zh-tw, zh-cn, fr, de, es, it, pt, id, th. */
    val language: String,
    @SerialName("set_name") val setName: String = "",
    /** Magic set code ("m10") or Pokémon set symbol code, empty if not visible. */
    @SerialName("set_code") val setCode: String = "",
    /** Collector number as printed before the slash ("020"), empty if not visible. */
    @SerialName("collector_number") val collectorNumber: String = "",
    /** Number after the slash ("071"), empty if none. */
    @SerialName("set_total") val setTotal: String = "",
    /** Pokémon HP, 0 if none. */
    val hp: Int = 0,
    val confidence: Double = 0.0,
) {
    val isMagic get() = game.equals("magic", ignoreCase = true)

    /** Turns the AI's reading into the same shape the OCR parser produces, so the normal lookup can use it. */
    fun toParsedText(): ParsedCardText {
        fun blank(s: String) = s.trim().takeIf { it.isNotEmpty() }
        if (isMagic) {
            val num = blank(collectorNumber)?.trimStart('0')?.ifEmpty { "0" }
            // Scryfall's fuzzy search works on English names; Magic prints rarely differ in name anyway.
            val name = blank(englishName) ?: blank(printedName)
            return ParsedCardText(
                name = name, hp = null, number = num, setTotal = null,
                allText = listOfNotNull(printedName, englishName, setName).joinToString("\n"),
                languages = listOf("mtg"),
                mtg = MtgText(name, blank(setCode)?.lowercase(), num),
            )
        }
        val lang = language.trim().lowercase().takeIf { it in POKEMON_LANGUAGES } ?: "en"
        return ParsedCardText(
            name = blank(printedName) ?: blank(englishName),
            hp = hp.takeIf { it > 0 },
            number = blank(collectorNumber),
            setTotal = blank(setTotal),
            allText = listOfNotNull(printedName, hp.takeIf { it > 0 }?.let { "HP $it" }).joinToString("\n"),
            // European prints share English numbering, so English is a useful fallback.
            languages = if (lang in ASIAN) listOf(lang) else listOf(lang, "en").distinct(),
        )
    }

    companion object {
        val POKEMON_LANGUAGES = setOf("en", "ja", "ko", "zh-tw", "zh-cn", "fr", "de", "es", "it", "pt", "id", "th")
        private val ASIAN = setOf("ja", "ko", "zh-tw", "zh-cn", "id", "th")
    }
}

/**
 * Recognises a card from the photo alone with Claude's vision model, in any
 * language, and gives its English name. Used when on-phone text reading
 * couldn't identify the card. Needs the user's Anthropic API key.
 */
class ClaudeCardIdentifier(apiKey: String, private val model: String = ClaudeCardInspector.DEFAULT_MODEL) {

    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .timeout(Duration.ofSeconds(120))
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    /** @param jpegBase64 the card photo, JPEG, base64, long side ≤ 1568 px. */
    fun identify(jpegBase64: String, ocrHint: String? = null): AiCardId {
        val content = listOf(
            BetaContentBlockParam.ofImage(
                BetaImageBlockParam.builder()
                    .source(
                        BetaBase64ImageSource.builder()
                            .mediaType(BetaBase64ImageSource.MediaType.IMAGE_JPEG)
                            .data(jpegBase64)
                            .build()
                    )
                    .build()
            ),
            BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(prompt(ocrHint)).build()),
        )
        val params = MessageCreateParams.builder()
            .model(model)
            .maxTokens(4000L)
            .system(SYSTEM_PROMPT)
            .addUserMessageOfContentBlockParams(content)
            .outputConfig(
                BetaOutputConfig.builder()
                    .effort(BetaOutputConfig.Effort.MEDIUM)
                    .format(BetaJsonOutputFormat.builder().schema(schema()).build())
                    .build()
            )
            .addBeta("server-side-fallback-2026-07-01")
            .fallbacksDefault()
            .build()

        val response = try {
            client.beta().messages().create(params)
        } catch (e: Exception) {
            throw AiInspectionException("AI request failed: ${e.message}", e)
        }
        val stop = response.stopReason().map { it.asString() }.orElse("")
        if (stop == "refusal") throw AiInspectionException("The AI declined to analyse this image.")
        if (stop == "max_tokens") throw AiInspectionException("The AI response was cut off. Try again.")
        val text = response.content().mapNotNull { block -> block.text().map { it.text() }.orElse(null) }.joinToString("")
        if (text.isBlank()) throw AiInspectionException("The AI returned no result.")
        return try {
            json.decodeFromString(AiCardId.serializer(), text)
        } catch (e: Exception) {
            throw AiInspectionException("Couldn't read the AI result.", e)
        }
    }

    private fun prompt(ocrHint: String?) = buildString {
        appendLine("Identify this trading card so it can be looked up in a card database.")
        appendLine("- printed_name: the card's name exactly as printed, in its own language and script (e.g. 洗翠 卡蒂狗, ピカチュウex, Glurak-ex).")
        appendLine("- english_name: the official English name of the same card (e.g. Hisuian Growlithe, Pikachu ex, Charizard-EX). Keep suffixes like ex, GX, V, VMAX, VSTAR.")
        appendLine("- language: the print language as a code: en, ja, ko, zh-tw (Traditional Chinese), zh-cn (Simplified Chinese), fr, de, es, it, pt, id, th. Use en for Magic printed in English.")
        appendLine("- collector_number and set_total: from the bottom of the card, e.g. 020/071 gives 020 and 071. Leave empty if you can't read them; don't guess.")
        appendLine("- set_code: for Magic, the set code at the bottom left (e.g. M10). For Pokémon, the set mark code if printed (e.g. SV2a), else empty.")
        appendLine("- confidence: 0-1, how sure you are of the name and number.")
        if (!ocrHint.isNullOrBlank()) {
            appendLine()
            appendLine("On-phone text recognition read (may contain errors):")
            appendLine(ocrHint.take(1500))
        }
    }

    private fun schema(): BetaJsonOutputFormat.Schema {
        fun str(desc: String) = mapOf("type" to "string", "description" to desc)
        val props = linkedMapOf<String, Any>(
            "game" to mapOf("type" to "string", "enum" to listOf("pokemon", "magic", "other")),
            "printed_name" to str("Name as printed, original language"),
            "english_name" to str("Official English name"),
            "language" to mapOf("type" to "string", "enum" to AiCardId.POKEMON_LANGUAGES.toList() + "other"),
            "set_name" to str("Set name, or empty"),
            "set_code" to str("Set code, or empty"),
            "collector_number" to str("Number before the slash, or empty"),
            "set_total" to str("Number after the slash, or empty"),
            "hp" to mapOf("type" to "integer", "description" to "HP, 0 if none"),
            "confidence" to mapOf("type" to "number", "description" to "0-1"),
        )
        return BetaJsonOutputFormat.Schema.builder()
            .putAdditionalProperty("type", JsonValue.from("object"))
            .putAdditionalProperty("properties", JsonValue.from(props))
            .putAdditionalProperty("required", JsonValue.from(props.keys.toList()))
            .putAdditionalProperty("additionalProperties", JsonValue.from(false))
            .build()
    }

    companion object {
        private const val SYSTEM_PROMPT =
            "You are an expert on Pokémon TCG and Magic: The Gathering cards in every print language, including " +
                "Japanese, Korean, Traditional and Simplified Chinese. You identify cards from phone photos and know " +
                "each card's official English name. Report only what you can read or are confident of."
    }
}
