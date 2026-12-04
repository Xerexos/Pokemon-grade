package com.pokegrade.app

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.pokegrade.app.analysis.Analysis
import com.pokegrade.app.analysis.CardAnalyzer
import com.pokegrade.app.data.DatasetUploader
import com.pokegrade.app.data.ScanLabel
import com.pokegrade.app.data.ScanRecord
import com.pokegrade.app.data.ScanStore
import com.pokegrade.app.data.ValuePoint
import com.pokegrade.core.grading.Grader
import com.pokegrade.core.pricing.EnglishNames
import com.pokegrade.core.pricing.PriceEstimator
import java.util.UUID
import com.pokegrade.app.data.Settings
import com.pokegrade.core.ai.AiInspection
import com.pokegrade.core.catalog.CardBrief
import com.pokegrade.core.catalog.TcgCard
import kotlinx.coroutines.launch
import com.pokegrade.app.analysis.CardRecognizer
import com.pokegrade.app.analysis.GradeModel

sealed interface Screen {
    data object Consent : Screen
    data object Camera : Screen
    data object BackCamera : Screen
    data class Working(val message: String) : Screen
    data class Result(val analysis: Analysis) : Screen
    data class Error(val message: String) : Screen
    data object Settings : Screen
    data object Collection : Screen
    /** Dragging the card outline and border lines by hand. */
    data class AdjustOutline(val analysis: Analysis) : Screen
}

sealed interface AiState {
    data object Idle : AiState
    data object Running : AiState
    data class Done(val result: AiInspection) : AiState
    data class Failed(val message: String) : AiState
}

sealed interface UploadState {
    data object Idle : UploadState
    data object Uploading : UploadState
    data class Done(val scanId: String) : UploadState
    data class Failed(val message: String) : UploadState
}

/** The optional Magic picture index. */
sealed interface MagicIndexState {
    data object NotDownloaded : MagicIndexState
    data class Downloading(val progress: Float) : MagicIndexState
    data class Ready(val cards: Int, val built: String) : MagicIndexState
    data class Failed(val message: String) : MagicIndexState
}

sealed interface PsaState {
    data object Idle : PsaState
    data object NoToken : PsaState
    data object Loading : PsaState
    data class Done(val cert: com.pokegrade.core.grading.PsaCert) : PsaState
    data class Failed(val message: String) : PsaState
}

sealed interface SearchState {
    data object Closed : SearchState
    data class Open(
        val query: String = "",
        val language: String = "en",
        val loading: Boolean = false,
        val results: List<CardBrief> = emptyList(),
        val error: String? = null,
    ) : SearchState
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val settings = Settings(app)

    val dataset = DatasetUploader(app)

    var screen by mutableStateOf<Screen>(
        if (settings.acceptedPolicyVersion < POLICY_VERSION) Screen.Consent else Screen.Camera,
    )
        private set
    var upload by mutableStateOf<UploadState>(UploadState.Idle)
        private set
    var shareScans by mutableStateOf(settings.shareScans)
        private set
    /** Anonymous install ID, shown in Settings for deletion requests. */
    var anonymousId by mutableStateOf<String?>(null)
        private set
    var settingsMessage by mutableStateOf<String?>(null)
        private set
    var ai by mutableStateOf<AiState>(AiState.Idle)
        private set
    var search by mutableStateOf<SearchState>(SearchState.Closed)
        private set
    /** Show the value as a professionally graded slab instead of a raw card. */
    var showSlabValue by mutableStateOf(false)
    /** Bumped when the reference back changes, so the UI re-reads it. */
    var referenceVersion by mutableStateOf(0)
        private set

    private val recognizer = CardRecognizer(app)
    private val analyzer = CardAnalyzer(recognizer = recognizer, gradeModel = GradeModel.load(app))

    var magicIndex by mutableStateOf<MagicIndexState>(MagicIndexState.NotDownloaded)
        private set
    val hasPokemonIndex: Boolean by lazy { recognizer.hasPokemonIndex }

    /** Reads the Magic index's status (opens it, so call it off the main screen's first frame). */
    fun refreshMagicIndex() {
        if (magicIndex is MagicIndexState.Downloading) return
        viewModelScope.launch {
            val info = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { recognizer.magicInfo() }
            magicIndex = info?.let { MagicIndexState.Ready(it.first, it.second) } ?: MagicIndexState.NotDownloaded
        }
    }

    fun downloadMagicIndex() {
        if (magicIndex is MagicIndexState.Downloading) return
        magicIndex = MagicIndexState.Downloading(-1f)
        viewModelScope.launch {
            magicIndex = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    recognizer.downloadMagic { p -> magicIndex = MagicIndexState.Downloading(p) }
                    recognizer.magicInfo()
                }?.let { MagicIndexState.Ready(it.first, it.second) } ?: MagicIndexState.Failed("The download didn't open.")
            } catch (e: Exception) {
                MagicIndexState.Failed(e.message ?: "Download failed.")
            }
        }
    }

    fun deleteMagicIndex() {
        recognizer.deleteMagic()
        magicIndex = MagicIndexState.NotDownloaded
    }
    private var last: Analysis? = null

    // ------------------------------------------------- history & collection

    private val store = ScanStore(app)
    var scans by mutableStateOf<List<ScanRecord>>(emptyList())
        private set
    var valueHistory by mutableStateOf<List<ValuePoint>>(emptyList())
        private set
    var refreshing by mutableStateOf<String?>(null)
        private set
    /** History entry for the scan on screen (re-checks update the same entry). */
    var currentRecordId by mutableStateOf<String?>(null)
        private set

    init {
        viewModelScope.launch { store.load().let { scans = it.first; valueHistory = it.second } }
    }

    val collection get() = scans.filter { it.inCollection }
    val binders get() = (listOf(ScanRecord.DEFAULT_BINDER) + collection.map { it.binder }).distinct()
    val collectionValue get() = collection.sumOf { (it.valueUsd ?: 0.0) * it.quantity }

    fun openCollection() { screen = Screen.Collection }

    /** Bumped when grading-fee settings change, so the calculator recomputes. */
    var feesVersion by mutableStateOf(0)
        private set

    fun saveGradingCosts(fees: List<com.pokegrade.core.pricing.GradingFee>, shipping: Double, sellingPercent: Double) {
        settings.gradingFees = fees
        settings.shippingPerCard = shipping
        settings.sellingFeePercent = sellingPercent
        feesVersion++
    }

    fun resetGradingFees() {
        settings.resetGradingFees()
        feesVersion++
    }

    fun addToCollection(binder: String, quantity: Int) {
        val id = currentRecordId ?: return
        viewModelScope.launch {
            scans = store.update(id) { it.copy(inCollection = true, binder = binder.ifBlank { ScanRecord.DEFAULT_BINDER }, quantity = quantity.coerceAtLeast(1)) }
        }
    }

    fun updateCollectionItem(id: String, binder: String, quantity: Int) {
        viewModelScope.launch {
            scans = store.update(id) { it.copy(binder = binder.ifBlank { ScanRecord.DEFAULT_BINDER }, quantity = quantity.coerceAtLeast(1), inCollection = true) }
        }
    }

    fun removeFromCollection(id: String) {
        viewModelScope.launch { scans = store.update(id) { it.copy(inCollection = false) } }
    }

    fun deleteScan(id: String) {
        viewModelScope.launch { scans = store.delete(id) }
    }

    fun thumbnail(r: ScanRecord) = store.thumbnailFile(r)

    /** Re-check today's price for every identified card in the collection. */
    fun refreshPrices() {
        if (refreshing != null) return
        viewModelScope.launch {
            val items = collection.filter { it.cardId != null }
            val updated = mutableListOf<ScanRecord>()
            items.forEachIndexed { i, r ->
                refreshing = "Updating ${i + 1} of ${items.size}…"
                runCatching { analyzer.getCard(r.cardId!!, r.language) }.getOrNull()?.let { card ->
                    val grader = Grader.fromCode(r.slabCompany)
                    val p = when {
                        r.slabGrade != null -> PriceEstimator.estimate(card, r.slabGrade, gradedSlab = true, grader = grader ?: Grader.PSA)
                        r.gradeReliable && r.grade != null -> PriceEstimator.estimate(card, r.grade)
                        else -> PriceEstimator.estimate(card, null)
                    }
                    updated += r.copy(valueUsd = p.estimatedValueUsd, priceSource = p.source, priceUpdatedAt = System.currentTimeMillis())
                }
            }
            val total = (collection.associateBy { it.id } + updated.associateBy { it.id }).values
                .sumOf { (it.valueUsd ?: 0.0) * it.quantity }
            val (s, h) = store.replaceAll(updated, total)
            scans = s
            valueHistory = h
            refreshing = null
        }
    }

    /** Save (or update) the history entry for the analysis on screen. */
    private fun record(a: Analysis) {
        val id = currentRecordId ?: UUID.randomUUID().toString().also { currentRecordId = it }
        val existing = scans.firstOrNull { it.id == id }
        val card = a.card
        val slab = a.slab
        val price = card?.let {
            when {
                slab?.grade != null -> PriceEstimator.estimate(it, slab.grade, gradedSlab = true, grader = slab.grader ?: Grader.PSA)
                a.grade.reliable -> PriceEstimator.estimate(it, a.grade.overall)
                else -> PriceEstimator.estimate(it, null)
            }
        }
        val name = card?.name ?: a.text.name ?: "Unknown card"
        val rec = ScanRecord(
            id = id,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            cardId = card?.id,
            language = card?.language ?: a.text.languages.firstOrNull() ?: "en",
            name = name,
            englishName = EnglishNames.translate(name)?.takeIf { it != name },
            setName = card?.set?.name,
            number = card?.number ?: a.text.number,
            rarity = card?.rarity,
            grade = a.grade.overall,
            gradeReliable = a.grade.reliable,
            slabCompany = slab?.company,
            slabGrade = slab?.grade,
            slabCert = slab?.certNumber,
            valueUsd = price?.estimatedValueUsd,
            priceSource = price?.source,
            priceUpdatedAt = price?.let { System.currentTimeMillis() },
            verdict = a.authenticity.verdict.label,
        )
        viewModelScope.launch { scans = store.upsert(rec, if (existing == null) a.cardBitmap else null) }
    }

    // ---------------------------------------------------------- consent

    fun acceptPolicy(share: Boolean) {
        settings.acceptedPolicyVersion = POLICY_VERSION
        updateShareScans(share)
        screen = Screen.Camera
    }

    fun updateShareScans(on: Boolean) {
        settings.shareScans = on
        shareScans = on
        if (on) loadAnonymousId()
    }

    fun loadAnonymousId() {
        if (!dataset.available) return
        viewModelScope.launch { anonymousId = runCatching { dataset.anonymousId() }.getOrNull() }
    }

    // ---------------------------------------------------------- dataset

    fun uploadScan(label: ScanLabel) {
        val current = last ?: return
        upload = UploadState.Uploading
        viewModelScope.launch {
            upload = try {
                UploadState.Done(dataset.upload(current, label))
            } catch (e: Exception) {
                UploadState.Failed(e.message ?: "Upload failed.")
            }
        }
    }

    fun deleteMyScans() {
        settingsMessage = "Deleting…"
        viewModelScope.launch {
            settingsMessage = try {
                "Deleted ${dataset.deleteMine()} uploaded scan(s)."
            } catch (e: Exception) {
                "Couldn't delete: ${e.message}"
            }
        }
    }

    fun onPhoto(photo: Bitmap) {
        currentRecordId = null
        ai = AiState.Idle
        upload = UploadState.Idle
        screen = Screen.Working("Starting…")
        viewModelScope.launch {
            try {
                val result = analyzer.analyze(photo) { screen = Screen.Working(it) }
                show(result)
                if (settings.autoAi && settings.hasAi) runAi()
            } catch (e: Exception) {
                screen = Screen.Error(e.message ?: "Something went wrong analysing the photo.")
            }
        }
    }

    fun chooseCard(card: TcgCard) {
        val current = last ?: return
        ai = AiState.Idle
        viewModelScope.launch { show(analyzer.withCard(current, card)) }
    }

    // ------------------------------------------------------------ search

    fun openSearch() {
        search = SearchState.Open(
            query = last?.text?.name.orEmpty(),
            language = if (last?.card?.id?.startsWith("mtg:") == true || last?.text?.isMagic == true) "mtg"
            else last?.card?.language ?: last?.text?.languages?.firstOrNull() ?: "en",
        )
        if ((search as SearchState.Open).query.isNotBlank()) runSearch()
    }

    fun closeSearch() { search = SearchState.Closed }

    fun updateQuery(q: String) {
        val s = search as? SearchState.Open ?: return
        search = s.copy(query = q)
    }

    fun updateSearchLanguage(lang: String) {
        val s = search as? SearchState.Open ?: return
        search = s.copy(language = lang, results = emptyList())
        runSearch()
    }

    fun runSearch() {
        val s = search as? SearchState.Open ?: return
        if (s.query.isBlank()) return
        search = s.copy(loading = true, error = null)
        viewModelScope.launch {
            search = try {
                val results = analyzer.search(s.query, s.language)
                s.copy(loading = false, results = results, error = if (results.isEmpty()) "No cards named \"${s.query}\"." else null)
            } catch (e: Exception) {
                s.copy(loading = false, error = "Search failed: ${e.message}")
            }
        }
    }

    fun pickSearchResult(brief: CardBrief) {
        val current = last ?: return
        search = SearchState.Closed
        ai = AiState.Idle
        screen = Screen.Working("Loading ${brief.name}…")
        viewModelScope.launch {
            try {
                show(analyzer.withCard(current, analyzer.getCard(brief.id, brief.language)))
            } catch (e: Exception) {
                show(current)
            }
        }
    }

    // -------------------------------------------------------------- back

    fun scanBack() { screen = Screen.BackCamera }

    fun onBackPhoto(photo: Bitmap) {
        val current = last ?: return
        screen = Screen.Working("Checking the back…")
        viewModelScope.launch {
            try {
                show(analyzer.withBack(current, photo, settings.referenceBack))
            } catch (e: Exception) {
                screen = Screen.Error(e.message ?: "Couldn't analyse the back.")
            }
        }
    }

    /** Save the current back as the user's known-genuine reference. */
    fun saveBackAsReference() {
        val current = last ?: return
        val back = current.back ?: return
        settings.referenceBack = back.features
        referenceVersion++
        // Re-run the back checks against the new reference.
        viewModelScope.launch {
            show(analyzer.withBack(current, back.bitmap, back.features))
        }
    }

    fun clearReference() {
        settings.referenceBack = null
        referenceVersion++
    }

    // ---------------------------------------------------------------- AI

    fun runAi() {
        val current = last ?: return
        if (!settings.hasAi) return
        ai = AiState.Running
        viewModelScope.launch {
            ai = try {
                AiState.Done(analyzer.aiInspect(settings.anthropicApiKey, current))
            } catch (e: Exception) {
                AiState.Failed(e.message ?: "AI request failed.")
            }
        }
    }

    /** Progress text while the AI identifies the card, or null. */
    var identifying by mutableStateOf<String?>(null)
        private set
    var identifyError by mutableStateOf<String?>(null)
        private set

    /** Recognise the card from the photo alone (any language) and look it up again. */
    fun identifyWithAi() {
        val current = last ?: return
        if (!settings.hasAi || identifying != null) return
        identifyError = null
        identifying = "Asking the AI to identify the card…"
        viewModelScope.launch {
            try {
                val result = analyzer.identifyWithAi(settings.anthropicApiKey, current) { identifying = it }
                ai = AiState.Idle
                show(result)
                if (result.card == null && result.englishMatch == null) {
                    identifyError = "The AI read it as \"${result.aiId?.englishName ?: result.text.name}\", but the database has no match. " +
                        "Use the marketplace buttons for a price."
                }
            } catch (e: Exception) {
                identifyError = e.message ?: "AI identification failed."
            } finally {
                identifying = null
            }
        }
    }

    // ------------------------------------------------- manual outline

    fun openAdjust() {
        val current = last ?: return
        if (current.workingPhoto == null) return
        screen = Screen.AdjustOutline(current)
    }

    fun closeAdjust() {
        last?.let { screen = Screen.Result(it) }
    }

    fun applyOutline(outline: com.pokegrade.core.grading.ManualOutline) {
        val current = last ?: return
        screen = Screen.Working("Re-grading with your outline…")
        viewModelScope.launch {
            try {
                ai = AiState.Idle
                show(analyzer.withManualOutline(current, outline))
            } catch (e: Exception) {
                screen = Screen.Error(e.message ?: "Couldn't re-grade the card.")
            }
        }
    }

    // ---------------------------------------------------------- navigation

    fun openSettings() {
        settingsMessage = null
        refreshMagicIndex()
        if (shareScans) loadAnonymousId()
        screen = Screen.Settings
    }

    fun saveSettings(anthropicKey: String, autoAi: Boolean, psaToken: String = settings.psaToken) {
        settings.anthropicApiKey = anthropicKey
        settings.autoAi = autoAi
        settings.psaToken = psaToken
        back()
    }

    // ------------------------------------------------------------- PSA

    var psa by mutableStateOf<PsaState>(PsaState.Idle)
        private set

    /**
     * Cert to check with PSA, only for slabs known to be PSA: asking PSA about another
     * grader's cert would come back "no record" and wrongly look like a fake slab.
     */
    private fun psaCert(a: Analysis): String? {
        val company = a.slabCode?.company ?: a.slab?.company
        val cert = a.slabCode?.cert ?: a.slab?.certNumber
        return cert?.takeIf { company == "PSA" }
    }

    fun checkPsa(force: Boolean = false) {
        val a = last ?: return
        val cert = psaCert(a) ?: run { psa = PsaState.Idle; return }
        if (!force) settings.cachedPsa(cert)?.let { applyPsa(a, it); return }
        if (settings.psaToken.isBlank()) { psa = PsaState.NoToken; return }
        psa = PsaState.Loading
        viewModelScope.launch {
            psa = try {
                val c = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.pokegrade.core.grading.PsaClient(settings.psaToken).cert(cert)
                }
                settings.cachePsa(c)
                applyPsa(a, c)
                PsaState.Done(c)
            } catch (e: Exception) {
                PsaState.Failed(e.message ?: "PSA lookup failed.")
            }
        }
    }

    /** Fold the PSA result into the real-or-fake verdict. */
    private fun applyPsa(a: Analysis, c: com.pokegrade.core.grading.PsaCert) {
        psa = PsaState.Done(c)
        val labelGrade = a.slab?.grade
        val check = when {
            !c.found -> com.pokegrade.core.auth.AuthCheck("Slab cert (PSA)", com.pokegrade.core.auth.CheckStatus.FAIL,
                "PSA has no record of cert ${c.cert}. Re-check the number; a missing cert can mean a fake slab.", 3.0)
            labelGrade != null && c.grade != null && labelGrade != c.grade -> com.pokegrade.core.auth.AuthCheck("Slab cert (PSA)",
                com.pokegrade.core.auth.CheckStatus.FAIL, "Label shows ${labelGrade} but PSA's record says ${c.cardGrade}. Possible altered or fake slab.", 3.0)
            else -> com.pokegrade.core.auth.AuthCheck("Slab cert (PSA)", com.pokegrade.core.auth.CheckStatus.PASS,
                "PSA confirms cert ${c.cert}: ${c.description}, ${c.cardGrade ?: "graded"}.", 3.0)
        }
        val checks = a.authenticity.checks.filter { it.name != check.name } + check
        val updated = a.copy(authenticity = com.pokegrade.core.auth.AuthenticityChecker.summarize(checks))
        last = updated
        screen = Screen.Result(updated)
    }

    fun back() {
        screen = last?.let { Screen.Result(it) } ?: Screen.Camera
    }

    fun scanAnother() {
        last = null
        ai = AiState.Idle
        search = SearchState.Closed
        screen = Screen.Camera
    }

    companion object {
        /** Bump when PRIVACY.md changes so everyone re-accepts. */
        const val POLICY_VERSION = 1
    }

    private fun show(a: Analysis) {
        val fresh = last?.cardBitmap !== a.cardBitmap
        last = a
        screen = Screen.Result(a)
        record(a)
        if (fresh) { psa = PsaState.Idle; identifyError = null; checkPsa() }
    }
}
