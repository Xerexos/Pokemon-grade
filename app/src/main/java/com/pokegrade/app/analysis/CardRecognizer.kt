package com.pokegrade.app.analysis

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import com.pokegrade.core.catalog.CardIndex
import com.pokegrade.core.catalog.IndexHit
import com.pokegrade.core.catalog.IndexMatcher
import com.pokegrade.core.catalog.ParsedCardText
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/**
 * Recognises a card from the photo alone by comparing image fingerprints with
 * the picture index: Pokémon is bundled with the app, Magic is an optional
 * download (Settings).
 */
class CardRecognizer(private val context: Context) {

    private var embedder: ImageEmbedder? = null
    private var pokemon: CardIndex? = null
    private var magic: CardIndex? = null
    private var pokemonLoaded = false
    private var magicLoaded = false

    /**
     * The bundled Pokémon index's asset name. The build unpacks `.gz` assets and
     * drops the extension, so look for both names.
     */
    private val pokemonAsset: String? by lazy {
        POKEMON_ASSETS.firstOrNull { name -> runCatching { context.assets.open(name).close(); true }.getOrDefault(false) }
    }

    val hasPokemonIndex: Boolean get() = pokemonAsset != null

    val magicFile: File get() = File(context.filesDir, MAGIC_FILE)

    @Synchronized
    private fun embedder(): ImageEmbedder? {
        embedder?.let { return it }
        return runCatching {
            val options = ImageEmbedder.ImageEmbedderOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                .setRunningMode(RunningMode.IMAGE)
                .setL2Normalize(true)
                .setQuantize(false)
                .build()
            ImageEmbedder.createFromOptions(context, options)
        }.onFailure { Log.w(TAG, "Image model unavailable", it) }.getOrNull().also { embedder = it }
    }

    @Synchronized
    private fun pokemonIndex(): CardIndex? {
        if (!pokemonLoaded) {
            pokemonLoaded = true
            pokemon = runCatching { context.assets.open(pokemonAsset!!).use { CardIndex.read(it) } }
                .onFailure { Log.i(TAG, "No Pokémon picture index bundled") }.getOrNull()
        }
        return pokemon
    }

    @Synchronized
    private fun magicIndex(): CardIndex? {
        if (!magicLoaded) {
            magicLoaded = true
            magic = magicFile.takeIf { it.exists() }?.let { f -> runCatching { f.inputStream().use { CardIndex.read(it) } }.getOrNull() }
        }
        return magic
    }

    /** Info about the downloaded Magic index, or null if it isn't downloaded. */
    fun magicInfo(): Pair<Int, String>? = magicIndex()?.let { it.size to it.built }

    @Synchronized
    fun deleteMagic() {
        magicFile.delete()
        magic = null
        magicLoaded = false
    }

    /**
     * Downloads the Magic picture index, checks it opens, then swaps it in.
     * @param onProgress fraction 0..1, or -1 when the size is unknown.
     */
    fun downloadMagic(onProgress: (Float) -> Unit) {
        val tmp = File(context.cacheDir, "$MAGIC_FILE.part")
        var conn = URL(MAGIC_URL).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        // GitHub release downloads redirect to another host.
        var hops = 0
        while (conn.responseCode in 300..399 && hops++ < 5) {
            val next = conn.getHeaderField("Location") ?: break
            conn.disconnect()
            conn = URL(next).openConnection() as HttpURLConnection
        }
        if (conn.responseCode == 404) throw IllegalStateException("The Magic picture index hasn't been published yet.")
        if (conn.responseCode !in 200..299) throw IllegalStateException("Download failed (HTTP ${conn.responseCode}).")
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                var done = 0L
                var lastPct = -1
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else -1
                    if (pct != lastPct) { lastPct = pct; onProgress(if (total > 0) done.toFloat() / total else -1f) }
                }
            }
        }
        // Make sure it's a valid index before replacing the old one.
        tmp.inputStream().use { CardIndex.read(it) }.also { require(it.game == "magic") { "Downloaded file isn't the Magic index." } }
        synchronized(this) {
            if (!tmp.renameTo(magicFile)) { tmp.copyTo(magicFile, overwrite = true); tmp.delete() }
            magic = null
            magicLoaded = false
        }
    }

    /** The best picture matches from every available index, best first. */
    fun search(card: Bitmap, preferMagic: Boolean): List<IndexHit> {
        val indexes = listOfNotNull(pokemonIndex(), magicIndex())
        if (indexes.isEmpty()) return emptyList()
        val model = embedder() ?: return emptyList()
        val hits = indexes.flatMap { index ->
            val views = index.crops.map { box -> embed(model, crop(card, box)) ?: return@flatMap emptyList() }
            index.search(views, top = 10)
        }
        // Magic text on the card: only Magic hits make sense, and vice versa.
        val filtered = when {
            preferMagic && hits.any { it.isMagic } -> hits.filter { it.isMagic }
            !preferMagic && magic != null && hits.any { !it.isMagic } -> {
                val bestMagic = hits.filter { it.isMagic }.maxOfOrNull { it.score } ?: -9.0
                val bestPokemon = hits.filter { !it.isMagic }.maxOf { it.score }
                if (bestMagic > bestPokemon + 0.1) hits.filter { it.isMagic } else hits.filter { !it.isMagic }
            }
            else -> hits
        }
        return filtered.sortedByDescending { it.score }
    }

    /** The match to trust, if any, checked against the text the phone read. */
    fun recognize(card: Bitmap, text: ParsedCardText): Pair<IndexHit?, List<IndexHit>> {
        val hits = runCatching { search(card, text.isMagic) }.onFailure { Log.w(TAG, "Picture search failed", it) }.getOrDefault(emptyList())
        return IndexMatcher.pick(hits, text) to hits
    }

    private fun embed(model: ImageEmbedder, bmp: Bitmap): FloatArray? = runCatching {
        val argb = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        model.embed(BitmapImageBuilder(argb).build()).embeddingResult().embeddings()[0].floatEmbedding()
    }.onFailure { Log.w(TAG, "Embedding failed", it) }.getOrNull()

    private fun crop(src: Bitmap, box: FloatArray): Bitmap {
        if (box[0] <= 0f && box[1] <= 0f && box[2] >= 1f && box[3] >= 1f) return src
        val l = (box[0] * src.width).roundToInt().coerceIn(0, src.width - 1)
        val t = (box[1] * src.height).roundToInt().coerceIn(0, src.height - 1)
        val r = (box[2] * src.width).roundToInt().coerceIn(l + 1, src.width)
        val b = (box[3] * src.height).roundToInt().coerceIn(t + 1, src.height)
        return Bitmap.createBitmap(src, l, t, r - l, b - t)
    }

    companion object {
        private const val TAG = "CardRecognizer"
        const val MODEL_ASSET = "card_embedder.tflite"
        const val POKEMON_ASSET = "pokemon_index.bin.gz"
        /** As downloaded by the build, and as Android packs it (unpacked, without ".gz"). */
        private val POKEMON_ASSETS = listOf(POKEMON_ASSET, POKEMON_ASSET.removeSuffix(".gz"))
        const val MAGIC_FILE = "magic_index.bin.gz"
        const val MAGIC_URL = "https://github.com/Xerexos/Pokemon-grade/releases/download/card-index/magic_index.bin.gz"
    }
}
