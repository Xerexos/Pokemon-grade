package com.pokegrade.app.analysis

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.pokegrade.core.ai.AiInspection
import com.pokegrade.core.ai.ClaudeCardInspector
import com.pokegrade.core.ai.ClaudeCardIdentifier
import com.pokegrade.core.catalog.IndexHit
import com.pokegrade.core.grading.ManualOutline
import com.pokegrade.core.grading.CardBounds
import com.pokegrade.core.catalog.ScryfallClient
import com.pokegrade.core.ai.AiCardId
import com.pokegrade.core.ai.AiInspectionException
import com.pokegrade.core.pricing.EnglishNames
import com.pokegrade.core.auth.AuthCheck
import com.pokegrade.core.auth.AuthenticityChecker
import com.pokegrade.core.auth.AuthenticityReport
import com.pokegrade.core.auth.BackChecker
import com.pokegrade.core.auth.BackFeatures
import com.pokegrade.core.auth.CheckStatus
import com.pokegrade.core.catalog.CardBrief
import com.pokegrade.core.catalog.CardCatalog
import com.pokegrade.core.catalog.CardRanker
import com.pokegrade.core.catalog.CardTextParser
import com.pokegrade.core.catalog.OcrLine
import com.pokegrade.core.catalog.ParsedCardText
import com.pokegrade.core.catalog.TcgCard
import com.pokegrade.core.catalog.TcgDexClient
import com.pokegrade.core.catalog.GameCatalog
import com.pokegrade.core.catalog.isMagic
import com.pokegrade.core.grading.CardGrader
import com.pokegrade.core.grading.GradeResult
import com.pokegrade.core.grading.SlabLabel
import com.pokegrade.core.grading.SlabLabelParser
import com.pokegrade.core.grading.SlabCode
import com.pokegrade.core.grading.SlabCodeParser
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.pokegrade.core.image.PerspectiveFix
import com.pokegrade.core.image.Pt
import com.pokegrade.core.image.RgbImage
import com.pokegrade.core.pricing.PriceEstimate
import com.pokegrade.core.pricing.PriceEstimator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.URL
import kotlin.math.max
import kotlin.math.roundToInt

data class BackScan(
    val bitmap: Bitmap,
    val features: BackFeatures,
    val checks: List<AuthCheck>,
    val outlineOk: Boolean,
    /** Wear measured on the back (corners, edges, surface). */
    val grade: GradeResult? = null,
)

data class Analysis(
    val cardBitmap: Bitmap,
    val grade: GradeResult,
    val text: ParsedCardText,
    val candidates: List<TcgCard>,
    val card: TcgCard?,
    val authenticity: AuthenticityReport,
    val price: PriceEstimate?,
    val lookupError: String? = null,
    val back: BackScan? = null,
    /** Set when the card is in a graded slab and we could read the label. */
    val slab: SlabLabel? = null,
    /** Front-only grade, kept so a rescanned back replaces (not stacks on) the old one. */
    val frontGrade: GradeResult? = null,
    /** Cert read from the slab's barcode/QR code. */
    val slabCode: SlabCode? = null,
    /** For non-English cards: the English printing with the same artwork, as a price reference. */
    val englishMatch: EnglishMatch? = null,
    /** Set when the card was identified by the AI rather than on-phone text reading. */
    val aiId: AiCardId? = null,
    /** The picture-index match used to identify the card, when text reading couldn't. */
    val pictureMatch: IndexHit? = null,
    /** The whole photo at grading size, for adjusting the outline by hand. */
    val workingPhoto: Bitmap? = null,
    /** Rows cut off the top of [workingPhoto] (a slab label) before grading. */
    val offsetY: Int = 0,
    /** Set when the outline and borders were placed by hand. */
    val manual: ManualOutline? = null,
)

/** The English version of a foreign card, found by name and confirmed by artwork. */
data class EnglishMatch(
    val card: TcgCard,
    /** Artwork similarity with the photo, -1..1. */
    val similarity: Double,
    val price: PriceEstimate?,
)

/**
 * The whole pipeline: computer-vision grading → OCR → database lookup →
 * authenticity checks → price. Everything runs on the phone except the card
 * lookup (TCGdex) and the optional AI opinion.
 */
class CardAnalyzer(
    private val catalog: CardCatalog = GameCatalog(),
    /** Picture recognition; null turns it off. */
    val recognizer: CardRecognizer? = null,
    /** Trained grading model, blended into the measured grade when bundled. */
    private val gradeModel: GradeModel? = null,
) {

    private val grader = CardGrader()
    private val latin = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val japanese = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
    private val chinese = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    private val korean = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
    private val referenceCache = HashMap<String, RgbImage?>()
    private val barcodes = BarcodeScanning.getClient(
        BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_CODE_128, Barcode.FORMAT_CODE_39, Barcode.FORMAT_QR_CODE, Barcode.FORMAT_DATA_MATRIX)
            .build(),
    )

    suspend fun analyze(original: Bitmap, onProgress: (String) -> Unit): Analysis {
        // Downscale to the grader's working size so its bounds map 1:1 onto this bitmap.
        var photo = original
        var working = withContext(Dispatchers.Default) { downscale(photo, GRADER_SIZE) }

        // A card lying a few degrees off straight: turn the photo upright first, so
        // the outline, crop, text reading and the hand outline tool all see it straight.
        val tilt = withContext(Dispatchers.Default) { grader.estimateTilt(working.toRgbImage()) }
        if (tilt != 0.0) {
            onProgress("Straightening the card…")
            withContext(Dispatchers.Default) {
                // Cards are cropped at up to 2600 px, so a 4000 px copy keeps all the detail used.
                photo = rotated(downscale(original, 4000), tilt)
                working = downscale(photo, GRADER_SIZE)
            }
        }

        // Is it in a graded slab? Read the label (label text is small, so use a
        // high-resolution copy) and only measure the card below it.
        onProgress("Looking for a slab label…")
        val hi = downscale(photo, 2400)
        var slab = recognize(latin, InputImage.fromBitmap(hi, 0), hi)?.let(SlabLabelParser::parse)
        // The label's barcode/QR code is a more reliable source of the cert number.
        val code = readSlabCode(hi)
        if (slab != null && code != null) {
            slab = slab.copy(certNumber = code.cert, company = slab.company ?: code.company)
        }

        // Taken at an angle (not from straight above): flatten the card so its
        // borders, and so its centering, are measured as they really are. Not for
        // slabs: the flattened picture is just the card, which would lose the label.
        val perspective: PerspectiveFix? = if (slab != null) null else {
            val fix = withContext(Dispatchers.Default) { grader.estimatePerspective(working.toRgbImage()) }
            if (fix != null) {
                onProgress("Flattening the angled photo…")
                withContext(Dispatchers.Default) {
                    val big = downscale(photo, 4000)
                    photo = warped(big, fix.scaled(big.width.toDouble() / working.width))
                    working = downscale(photo, GRADER_SIZE)
                }
            }
            fix
        }
        fun annotate(g: GradeResult): GradeResult {
            var r = g
            if (tilt != 0.0) r = r.copy(tiltDegrees = tilt, notes = r.notes + CardGrader.tiltNote(tilt))
            perspective?.let { p -> r = r.copy(perspective = p, notes = r.notes + CardGrader.perspectiveNote(p)) }
            return r
        }

        onProgress("Measuring centering, corners, edges and surface…")
        var offsetY = slabOffset(slab, working.height)
        var (grade, cardBitmap) = measure(photo, working, offsetY)
        grade = annotate(grade)

        onProgress("Reading card text…")
        var (text, lines) = readText(cardBitmap)

        // Second chance: if the card crop still contains a label (e.g. the label
        // text was too small in the whole photo), cut it off and measure again.
        if (slab == null) {
            SlabLabelParser.parse(lines)?.let { inCrop ->
                slab = inCrop
                offsetY = (grade.bounds.top + inCrop.labelBottom * grade.bounds.height + 0.01 * working.height)
                    .toInt().coerceIn(0, working.height * 2 / 3)
                measure(photo, working, offsetY).let { grade = annotate(it.first); cardBitmap = it.second }
                readText(cardBitmap).let { text = it.first; lines = it.second }
            }
        }

        onProgress("Looking up ${text.name ?: "card"}…")
        var lookupError: String? = null
        var ranked = try {
            withContext(Dispatchers.IO) { catalog.findCandidates(text) }
        } catch (e: Exception) {
            lookupError = "Card lookup failed (${e.message ?: "network error"}). Check your connection."
            emptyList()
        }

        // Text reading didn't find it: recognise the card from the picture.
        var picture: IndexHit? = null
        var pictureEnglish: TcgCard? = null
        if (ranked.isEmpty() && recognizer != null) {
            onProgress("Recognising the card from the picture…")
            val cardForSearch = cardBitmap
            picture = withContext(Dispatchers.Default) { recognizer.recognize(cardForSearch, text).first }
            picture?.let { hit ->
                onProgress("Looking up ${hit.entry.name}…")
                val found = runCatching { withContext(Dispatchers.IO) { findFromPicture(hit) } }.getOrDefault(emptyList())
                val lang = text.languages.firstOrNull() ?: "en"
                when {
                    hit.isMagic || lang == "en" -> ranked = found
                    else -> {
                        // A foreign card with the same artwork as an English one. European prints share
                        // English numbering, so look for the local print by number; otherwise keep the
                        // English card as the reference.
                        pictureEnglish = found.firstOrNull()
                        ranked = runCatching {
                            withContext(Dispatchers.IO) {
                                catalog.findCandidates(text.copy(number = text.number ?: hit.entry.number, setTotal = text.setTotal ?: hit.entry.setTotal.ifBlank { null }))
                            }
                        }.getOrDefault(emptyList())
                    }
                }
            }
        }

        val candidates = if (ranked.size > 1) {
            onProgress("Comparing with official cards…")
            pickByPhoto(cardBitmap, ranked, text)
        } else ranked
        val result = finish(cardBitmap, grade, text, candidates, candidates.firstOrNull(), lookupError, null, onProgress)
            .copy(slab = slab, slabCode = code, pictureMatch = picture, workingPhoto = working, offsetY = offsetY)
        val english = pictureEnglish
        if (english != null && picture != null && result.card?.language != "en") {
            val price = PriceEstimator.estimate(english, if (result.grade.reliable) result.grade.overall else null)
            return result.copy(englishMatch = EnglishMatch(english, picture.score / 2, price))
        }
        return withEnglish(result, onProgress)
    }

    /** Database cards for a picture match: the exact Magic printing, or a Pokémon lookup by name and number. */
    private fun findFromPicture(hit: IndexHit): List<TcgCard> {
        if (hit.isMagic) {
            val exact = hit.entry.id?.let { id -> runCatching { catalog.getCard(ScryfallClient.PREFIX + id, ScryfallClient.MAGIC) }.getOrNull() }
            val others = runCatching { catalog.findCandidates(hit.toParsedText()) }.getOrDefault(emptyList())
            return listOfNotNull(exact) + others.filter { it.id != exact?.id }
        }
        return catalog.findCandidates(hit.toParsedText())
    }

    /**
     * Identifies the card from the photo alone with Claude, then looks it up
     * with what it read. Used when on-phone text reading couldn't find it.
     */
    suspend fun identifyWithAi(apiKey: String, a: Analysis, onProgress: (String) -> Unit = {}): Analysis {
        onProgress("Asking the AI to identify the card…")
        val id = withContext(Dispatchers.IO) {
            ClaudeCardIdentifier(apiKey).identify(toJpegBase64(a.cardBitmap), a.text.allText.takeIf { it.isNotBlank() })
        }
        if (id.game.equals("other", ignoreCase = true)) {
            throw AiInspectionException("The AI doesn't think this is a Pokémon or Magic card.")
        }
        val text = id.toParsedText()
        onProgress("Looking up ${id.englishName.ifBlank { id.printedName }}…")
        var lookupError: String? = null
        var ranked = try {
            withContext(Dispatchers.IO) { catalog.findCandidates(text) }
        } catch (e: Exception) {
            lookupError = "Card lookup failed (${e.message ?: "network error"}). Check your connection."
            emptyList()
        }
        // Some prints aren't in the database in their own language: try the English name in English.
        if (ranked.isEmpty() && lookupError == null && !id.isMagic && id.englishName.isNotBlank() && text.languages != listOf("en")) {
            ranked = runCatching {
                withContext(Dispatchers.IO) { catalog.findCandidates(text.copy(name = id.englishName, languages = listOf("en"))) }
            }.getOrDefault(emptyList())
        }
        val candidates = if (ranked.size > 1) pickByPhoto(a.cardBitmap, ranked, text) else ranked
        val result = finish(a.cardBitmap, a.grade, text, candidates, candidates.firstOrNull(), lookupError, a.back, onProgress)
            .copy(slab = a.slab, frontGrade = a.frontGrade, slabCode = a.slabCode, aiId = id,
                workingPhoto = a.workingPhoto, offsetY = a.offsetY, manual = a.manual)
        return withEnglish(result, onProgress, id.englishName.takeIf { it.isNotBlank() })
    }

    /**
     * For a non-English Pokémon card, finds the English printing with the same
     * artwork: translate the name, search the English cards, and keep the one
     * whose official image looks most like the photo.
     */
    private suspend fun withEnglish(a: Analysis, onProgress: (String) -> Unit, englishHint: String? = null): Analysis {
        if (a.card?.isMagic == true || a.text.isMagic) return a
        val lang = a.card?.language ?: a.text.languages.firstOrNull() ?: "en"
        if (lang == "en") return a.copy(englishMatch = null)
        val localName = a.card?.name ?: a.text.name
        val english = englishHint ?: localName?.let { EnglishNames.translate(it) } ?: return a
        onProgress("Finding the English version…")
        return try {
            val briefs = withContext(Dispatchers.IO) { catalog.searchByName(english, "en") }
                .ifEmpty {
                    // "Hisuian Growlithe" may be listed under the bare species name.
                    val bare = english.split(' ').filter { it.firstOrNull()?.isUpperCase() == true && !it.endsWith("ian") }.joinToString(" ")
                    if (bare.isNotBlank() && bare != english) withContext(Dispatchers.IO) { catalog.searchByName(bare, "en") } else emptyList()
                }
            if (briefs.isEmpty()) return a
            val photo = withContext(Dispatchers.Default) { a.cardBitmap.toRgbImage() }
            // Prefer the same collector number, then the newest prints.
            val number = a.text.number?.trimStart('0')
            val shortlist = briefs.sortedByDescending { b -> if (number != null && b.localId.trimStart('0') == number) 1 else 0 }
                .take(ENGLISH_SHORTLIST)
            val scored = shortlist.mapNotNull { b ->
                val ref = loadImage(b.smallImage ?: return@mapNotNull null) ?: return@mapNotNull null
                b to withContext(Dispatchers.Default) { AuthenticityChecker.layoutSimilarity(photo, ref) }
            }
            val (best, sim) = scored.maxByOrNull { it.second } ?: return a
            if (sim < MIN_ART_MATCH) return a.copy(englishMatch = null)
            val card = withContext(Dispatchers.IO) { catalog.getCard(best.id, "en") }
            val price = PriceEstimator.estimate(card, if (a.grade.reliable) a.grade.overall else null)
            a.copy(englishMatch = EnglishMatch(card, sim, price))
        } catch (e: Exception) {
            a
        }
    }

    /** Read a slab barcode/QR code anywhere in the photo. */
    private suspend fun readSlabCode(bmp: Bitmap): SlabCode? = try {
        val codes = barcodes.process(InputImage.fromBitmap(bmp, 0)).await()
        codes.mapNotNull { it.rawValue?.let(SlabCodeParser::parse) }
            .sortedByDescending { it.company != null }
            .firstOrNull()
    } catch (e: Exception) {
        null
    }

    private fun slabOffset(slab: SlabLabel?, height: Int): Int =
        if (slab == null) 0 else ((slab.labelBottom + 0.01) * height).toInt().coerceIn(0, height * 2 / 3)

    /** Grade the part of the photo below [offsetY] and crop the card at full resolution. */
    private suspend fun measure(photo: Bitmap, working: Bitmap, offsetY: Int): Pair<GradeResult, Bitmap> {
        val area = if (offsetY > 0) crop(working, 0, offsetY, working.width, working.height - offsetY) else working
        // analyze() has already straightened the photo.
        val grade = withContext(Dispatchers.Default) { grader.grade(area.toRgbImage(), straighten = false) }
        // Bounds are in the working image; crop the card from the full-resolution photo
        // (capped at 2000 px) so text reading, the AI check and uploads get the detail.
        val k = photo.width.toDouble() / working.width
        val card = downscale(
            crop(
                photo,
                (grade.bounds.left * k).toInt(), ((grade.bounds.top + offsetY) * k).toInt(),
                (grade.bounds.width * k).toInt(), (grade.bounds.height * k).toInt(),
            ),
            2600,
        )
        val refined = gradeModel?.let { m -> withContext(Dispatchers.Default) { m.refine(grade, card) } } ?: grade
        return refined to card
    }

    /**
     * Re-grade with an outline set by hand.
     * @param outline card edges and border widths in [Analysis.workingPhoto] pixels.
     */
    suspend fun withManualOutline(a: Analysis, outline: ManualOutline): Analysis {
        val working = a.workingPhoto ?: return a
        val off = a.offsetY
        val area = if (off > 0) crop(working, 0, off, working.width, working.height - off) else working
        val inArea = outline.copy(bounds = outline.bounds.let { CardBounds(it.left, it.top - off, it.right, it.bottom - off) })
        val measured = withContext(Dispatchers.Default) { grader.grade(area.toRgbImage(), inArea) }
        val b = measured.bounds
        val cardBitmap = crop(area, b.left, b.top, b.width, b.height)
        val front = gradeModel?.let { m -> withContext(Dispatchers.Default) { m.refine(measured, cardBitmap) } } ?: measured
        val combined = a.back?.grade?.let { CardGrader.combineWithBack(front, it) } ?: front
        val result = finish(cardBitmap, combined, a.text, a.candidates, a.card, a.lookupError, a.back) {}
        val english = a.englishMatch?.let { m ->
            m.copy(price = PriceEstimator.estimate(m.card, if (combined.reliable) combined.overall else null))
        }
        return result.copy(
            slab = a.slab, slabCode = a.slabCode, frontGrade = if (a.back != null) front else null,
            englishMatch = english, aiId = a.aiId, pictureMatch = a.pictureMatch,
            workingPhoto = working, offsetY = off, manual = outline,
        )
    }

    /**
     * Grade kept photos again with this version of the grader (for the raw-card
     * test set). [front] is the whole photo at grading size, [back] the back card.
     */
    suspend fun regrade(front: Bitmap, back: Bitmap?, outline: ManualOutline?): GradeResult = withContext(Dispatchers.Default) {
        val f = grader.grade(front.toRgbImage(), outline)
        val b = back?.let { runCatching { grader.grade(it.toRgbImage()) }.getOrNull() }
        if (b != null) CardGrader.combineWithBack(f, b) else f
    }

    /** Re-run authenticity and price for a different database match chosen by the user. */
    suspend fun withCard(a: Analysis, card: TcgCard, onProgress: (String) -> Unit = {}): Analysis {
        val candidates = if (a.candidates.any { it.id == card.id }) a.candidates else listOf(card) + a.candidates
        val result = finish(a.cardBitmap, a.grade, a.text, candidates, card, null, a.back, onProgress)
            .copy(slab = a.slab, frontGrade = a.frontGrade, slabCode = a.slabCode, aiId = a.aiId, pictureMatch = a.pictureMatch,
                workingPhoto = a.workingPhoto, offsetY = a.offsetY, manual = a.manual)
        val ai = a.aiId
        val hint = if (ai != null && ai.englishName.isNotBlank() && ai.printedName == card.name) ai.englishName else null
        return withEnglish(result, onProgress, hint)
    }

    suspend fun search(name: String, language: String): List<CardBrief> =
        withContext(Dispatchers.IO) { catalog.searchByName(name, language) }

    suspend fun getCard(id: String, language: String): TcgCard = withContext(Dispatchers.IO) { catalog.getCard(id, language) }

    /** Scan the back and fold its checks into the authenticity verdict. */
    suspend fun withBack(a: Analysis, photo: Bitmap, reference: BackFeatures?): Analysis {
        val back = withContext(Dispatchers.Default) {
            val located = grader.locateCard(downscale(photo, GRADER_SIZE).toRgbImage())
            val features = BackChecker.features(located.card)
            val checks = if (a.card?.isMagic == true || a.text.isMagic) {
                mutableListOf(AuthCheck("Back design", CheckStatus.SKIPPED, "The back check only knows Pokémon card backs.", 1.5))
            } else if (a.card?.language in ASIAN_BACKS) {
                // Japanese/Chinese/Korean cards use a different back design.
                mutableListOf(AuthCheck("Back design", CheckStatus.SKIPPED, "The back check only knows the international (English/European) back.", 1.5))
            } else BackChecker.check(features, reference).toMutableList()
            if (!located.outlineOk) {
                checks.add(0, AuthCheck("Back photo", CheckStatus.WARN, "Couldn't find the card's outline clearly; results may be off. Use a dark background.", 0.5))
            }
            // Grade the back's corners, edges and surface too.
            val backGrade = runCatching { grader.grade(located.card, straighten = false) }.getOrNull() // already upright
            BackScan(located.card.toBitmap(), features, checks, located.outlineOk, backGrade)
        }
        val front = a.frontGrade ?: a.grade
        val combined = back.grade?.let { CardGrader.combineWithBack(front, it) } ?: front
        return finish(a.cardBitmap, combined, a.text, a.candidates, a.card, a.lookupError, back) {}
            .copy(slab = a.slab, frontGrade = front, slabCode = a.slabCode, englishMatch = a.englishMatch?.let { m ->
                m.copy(price = PriceEstimator.estimate(m.card, if (combined.reliable) combined.overall else null))
            }, aiId = a.aiId, pictureMatch = a.pictureMatch,
                workingPhoto = a.workingPhoto, offsetY = a.offsetY, manual = a.manual)
    }

    private suspend fun finish(
        cardBitmap: Bitmap,
        grade: GradeResult,
        text: ParsedCardText,
        candidates: List<TcgCard>,
        card: TcgCard?,
        lookupError: String?,
        back: BackScan?,
        onProgress: (String) -> Unit,
    ): Analysis {
        onProgress("Checking authenticity…")
        val reference = card?.let { loadReference(it) }
        val auth = withContext(Dispatchers.Default) {
            AuthenticityChecker.check(
                text, card, cardBitmap.toRgbImage(), reference,
                lookupFailed = lookupError != null,
                extraChecks = back?.checks.orEmpty(),
            )
        }
        val price = card?.let { PriceEstimator.estimate(it, if (grade.reliable) grade.overall else null) }
        return Analysis(cardBitmap, grade, text, candidates, card, auth, price, lookupError, back)
    }

    /**
     * Several printings can share a name, HP and attacks (e.g. regular vs
     * full-art). Among the equally good text matches, pick the one whose
     * official image looks most like the photo.
     */
    private suspend fun pickByPhoto(photo: Bitmap, ranked: List<TcgCard>, text: ParsedCardText): List<TcgCard> {
        val top = ranked.take(4)
        val scores = top.associate { c ->
            val ref = loadReference(c)
            c.id to (ref?.let { AuthenticityChecker.layoutSimilarity(photo.toRgbImage(), it) } ?: -1.0)
        }
        val textRank = CardRanker.rank(top, text)
        // Keep text ranking as the main signal; the photo breaks ties and near-ties.
        val ordered = top.sortedByDescending { c -> (top.size - textRank.indexOf(c)) * 0.15 + (scores[c.id] ?: -1.0) }
        return ordered + ranked.drop(4)
    }

    suspend fun aiInspect(apiKey: String, a: Analysis): AiInspection = withContext(Dispatchers.IO) {
        ClaudeCardInspector(apiKey).inspect(toJpegBase64(a.cardBitmap), a.card, a.grade, a.back?.bitmap?.let(::toJpegBase64))
    }

    private fun toJpegBase64(bmp: Bitmap): String {
        val jpeg = downscale(bmp, 1568)
        val bytes = ByteArrayOutputStream().also { jpeg.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    /**
     * Reads the card with the Latin model and, if the text looks Asian (or the
     * Latin model finds almost nothing), with the Japanese, Chinese or Korean
     * model. Those models download through Play services on first use; if one
     * isn't ready yet we just fall back to what we have.
     */
    private suspend fun readText(card: Bitmap): Pair<ParsedCardText, List<OcrLine>> = coroutineScope {
        val image = InputImage.fromBitmap(card, 0)
        // Run every script's reader: English text on a card (or label) mustn't
        // hide Asian text. Each also reads Latin, so the richest result wins.
        val latinJob = async { recognize(latin, image, card) }
        val jaJob = async { recognize(japanese, image, card) }
        val zhJob = async { recognize(chinese, image, card) }
        val koJob = async { recognize(korean, image, card) }
        val latinLines = latinJob.await() ?: emptyList()
        val ja = jaJob.await()
        val zh = zhJob.await()
        val ko = koJob.await()

        val readers = linkedMapOf("latin" to latinLines)
        ja?.let { readers["ja"] = it }
        zh?.let { readers["zh"] = it }
        ko?.let { readers["ko"] = it }
        var text = CardTextParser.combine(readers)

        // Names on foil cards are small, low-contrast text. If an Asian card's name
        // wasn't read, read the name strip again, contrast-boosted and enlarged.
        val asianScript = cjkCount(readers.values.flatten()) + hangulCount(readers.values.flatten()) >= 2
        if (asianScript && (text.name == null || text.name!!.none { Character.isIdeographic(it.code) || it.code in 0x3040..0x30FF || it.code in 0xAC00..0xD7AF })) {
            val strip = headerStrip(card)
            val sImg = InputImage.fromBitmap(strip, 0)
            val extra = listOfNotNull(
                recognize(chinese, sImg, strip)?.let { "zh" to it },
                recognize(japanese, sImg, strip)?.let { "ja" to it },
                recognize(korean, sImg, strip)?.let { "ko" to it },
            )
            if (extra.isNotEmpty()) {
                // Map strip coordinates back onto the card (the strip is its top 18%).
                val merged = LinkedHashMap(readers)
                for ((k, lines) in extra) {
                    merged[k] = lines.map { it.copy(top = it.top * HEADER, height = it.height * HEADER) } + readers[k].orEmpty()
                }
                text = CardTextParser.combine(merged)
            }
        }
        // Labels are English even on Asian cards, so check the Latin lines for one too.
        text to readers.values.flatten().distinct()
    }

    /** Top of the card (name + HP), grayscale, contrast-stretched and enlarged for OCR. */
    private fun headerStrip(card: Bitmap): Bitmap {
        val h = (card.height * HEADER).toInt().coerceAtLeast(1)
        val strip = crop(card, 0, 0, card.width, h).toRgbImage()
        val luma = strip.lumaArray()
        val sorted = luma.sorted()
        val lo = sorted[(sorted.size * 0.03).toInt()]
        val hi = sorted[(sorted.size * 0.97).toInt().coerceAtMost(sorted.size - 1)]
        val range = (hi - lo).coerceAtLeast(1.0)
        val px = IntArray(luma.size) { i ->
            val v = ((luma[i] - lo) / range * 255).toInt().coerceIn(0, 255)
            RgbImage.rgb(v, v, v)
        }
        val boosted = RgbImage(strip.width, strip.height, px).toBitmap()
        val scale = (1600.0 / boosted.width).coerceIn(1.0, 2.5)
        return Bitmap.createScaledBitmap(boosted, (boosted.width * scale).toInt(), (boosted.height * scale).toInt(), true)
    }

    private fun kanaCount(lines: List<OcrLine>) = lines.sumOf { l ->
        l.text.count {
            val sc = Character.UnicodeScript.of(it.code)
            sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA
        }
    }

    private suspend fun recognize(r: TextRecognizer, image: InputImage, card: Bitmap): List<OcrLine>? = try {
        val result: Text = r.process(image).await()
        val w = card.width.toDouble()
        val h = card.height.toDouble()
        result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            OcrLine(line.text, box.left / w, box.top / h, box.height() / h)
        }
    } catch (e: Exception) {
        null // model not downloaded yet, or recognition failed
    }

    private fun cjkCount(lines: List<OcrLine>) = lines.sumOf { l ->
        l.text.count {
            val sc = Character.UnicodeScript.of(it.code)
            sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA || sc == Character.UnicodeScript.KATAKANA
        }
    }

    private fun hangulCount(lines: List<OcrLine>) = lines.sumOf { l ->
        l.text.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HANGUL }
    }

    private suspend fun loadReference(card: TcgCard): RgbImage? {
        val url = card.images.small ?: card.images.large ?: return null
        return loadImage(url)
    }

    private suspend fun loadImage(url: String): RgbImage? {
        if (referenceCache.containsKey(url)) return referenceCache[url]
        val img = withContext(Dispatchers.IO) {
            try {
                URL(url).openStream().use { BitmapFactory.decodeStream(it) }?.toRgbImage()
            } catch (e: Exception) {
                null
            }
        }
        referenceCache[url] = img
        return img
    }

    companion object {
        private const val GRADER_SIZE = 1200 // CardGrader.Config.workingSize
        /** Share of the card height that holds the name and HP. */
        private const val HEADER = 0.18
        /** English prints to compare artwork against. */
        private const val ENGLISH_SHORTLIST = 8
        /** Artwork similarity needed to call it the same card. */
        private const val MIN_ART_MATCH = 0.5
        private val ASIAN_BACKS = setOf("ja", "ko", "zh-tw", "zh-cn", "th", "id")

        fun downscale(bmp: Bitmap, longSide: Int): Bitmap {
            val long = max(bmp.width, bmp.height)
            if (long <= longSide) return bmp
            val s = longSide.toDouble() / long
            return Bitmap.createScaledBitmap(bmp, (bmp.width * s).roundToInt(), (bmp.height * s).roundToInt(), true)
        }

        /**
         * [src] turned [degrees] clockwise about its centre, same size, with edge
         * pixels repeated beyond the picture: the same as `RgbImage.rotate` in core,
         * so the grader's tilt estimate applies to this bitmap.
         */
        fun rotated(src: Bitmap, degrees: Double): Bitmap {
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val shader = android.graphics.BitmapShader(src, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
            shader.setLocalMatrix(android.graphics.Matrix().apply { postRotate(degrees.toFloat(), src.width / 2f, src.height / 2f) })
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
            android.graphics.Canvas(out).drawRect(0f, 0f, src.width.toFloat(), src.height.toFloat(), paint)
            return out
        }

        /**
         * The card in [src] flattened to a straight-on view of [fix.width] x [fix.height]:
         * the same mapping as `RgbImage.warp` in core (corners onto the target
         * rectangle, edge pixels repeated beyond the picture).
         */
        fun warped(src: Bitmap, fix: PerspectiveFix): Bitmap {
            val out = Bitmap.createBitmap(fix.width.coerceAtLeast(1), fix.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            fun pts(p: List<Pt>) = FloatArray(8) { i -> (if (i % 2 == 0) p[i / 2].x else p[i / 2].y).toFloat() }
            val m = android.graphics.Matrix()
            if (!m.setPolyToPoly(pts(fix.corners), 0, pts(fix.target), 0, 4)) return src
            val shader = android.graphics.BitmapShader(src, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
            shader.setLocalMatrix(m)
            val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply { this.shader = shader }
            android.graphics.Canvas(out).drawRect(0f, 0f, out.width.toFloat(), out.height.toFloat(), paint)
            return out
        }

        private fun crop(src: Bitmap, left: Int, top: Int, width: Int, height: Int): Bitmap {
            val l = left.coerceIn(0, src.width - 2)
            val t = top.coerceIn(0, src.height - 2)
            return Bitmap.createBitmap(src, l, t, width.coerceIn(1, src.width - l), height.coerceIn(1, src.height - t))
        }
    }
}

fun Bitmap.toRgbImage(): RgbImage {
    val bmp = if (config == Bitmap.Config.ARGB_8888) this else copy(Bitmap.Config.ARGB_8888, false)
    val px = IntArray(bmp.width * bmp.height)
    bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
    return RgbImage(bmp.width, bmp.height, px)
}

fun RgbImage.toBitmap(): Bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
