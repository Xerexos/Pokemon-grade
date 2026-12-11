package com.pokegrade.tools

import com.pokegrade.core.image.warp
import com.pokegrade.core.auth.BackChecker
import com.pokegrade.core.auth.BackFeatures
import com.pokegrade.core.grading.CardGrader
import com.pokegrade.core.grading.GradeAccuracy
import com.pokegrade.core.grading.GradeResult
import com.pokegrade.core.grading.GradedSample
import com.pokegrade.core.image.RgbImage
import kotlinx.serialization.json.Json
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Developer tools that run the app's analysis on folders of labelled photos.
 *
 *   ./gradlew :tools:run --args="backs  samples/backs   [--write-model]"
 *   ./gradlew :tools:run --args="grades samples/ebay [--report r.md] [--csv r.csv] [--raw] [--title T]"
 *   ./gradlew :tools:run --args="crops  samples/ebay --out samples/crops [--raw]"
 *
 * backs:  expects <dir>/real/ and <dir>/fake/ — prints how well each feature
 *         separates them, trains a logistic-regression model, reports held-out
 *         accuracy, and with --write-model saves it to core's resources so the
 *         app uses it.
 * grades: expects <dir>/<grade>/ (e.g. 10/, 9/, 8.5/) or a CSV with
 *         filename,grade — prints how far the app's grade is from the real one.
 */
fun main(args: Array<String>) {
    when (args.getOrNull(0)) {
        "backs" -> backs(File(args.getOrElse(1) { "samples/backs" }), args.contains("--write-model"))
        "grades" -> grades(File(args.getOrElse(1) { "samples/graded" }), args)
        "crops" -> crops(File(args.getOrElse(1) { "samples/ebay" }), args)
        else -> println("usage: backs <dir> [--write-model] | grades <dir> | crops <dir> --out <dir>")
    }
}

private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "bmp")

private fun images(dir: File): List<File> =
    dir.walkTopDown().filter { it.isFile && it.extension.lowercase() in IMAGE_EXT }.sorted().toList()

private fun load(f: File): RgbImage? = runCatching {
    val bi = ImageIO.read(f) ?: return null
    val px = IntArray(bi.width * bi.height)
    bi.getRGB(0, 0, bi.width, bi.height, px, 0, bi.width)
    RgbImage(bi.width, bi.height, px)
}.getOrNull()

// ------------------------------------------------------------------ backs

private fun backs(dir: File, writeModel: Boolean) {
    val locator = CardGrader()
    fun featuresOf(sub: String): List<Pair<File, BackFeatures>> = images(File(dir, sub)).mapNotNull { f ->
        val img = load(f) ?: return@mapNotNull null.also { println("  skip unreadable ${f.name}") }
        val located = locator.locateCard(img)
        // Dataset photos are often tight crops; fall back to the whole image.
        val card = if (located.outlineOk) located.card else img
        f to BackChecker.features(card)
    }
    val real = featuresOf("real")
    val fake = featuresOf("fake")
    println("Loaded ${real.size} real and ${fake.size} fake backs from $dir")
    if (real.size < 5 || fake.size < 5) { println("Need at least 5 of each."); return }

    println("\nFeature separation (Cohen's d; |d| > 0.8 is a strong signal):")
    BackFeatures.NAMES.forEachIndexed { j, name ->
        val a = real.map { it.second.vector()[j] }
        val b = fake.map { it.second.vector()[j] }
        val d = (b.average() - a.average()) / sqrt((variance(a) + variance(b)) / 2).coerceAtLeast(1e-9)
        println("  %-15s real %.3f ± %.3f   fake %.3f ± %.3f   d=%+.2f".format(name, a.average(), sqrt(variance(a)), b.average(), sqrt(variance(b)), d))
    }

    // 5-fold cross-validation.
    val all = real.map { it to false } + fake.map { it to true }
    val shuffled = all.shuffled(Random(42))
    var correct = 0
    var tp = 0; var fp = 0; var fn = 0
    for (k in 0 until 5) {
        val test = shuffled.filterIndexed { i, _ -> i % 5 == k }
        val train = shuffled.filterIndexed { i, _ -> i % 5 != k }
        val m = BackChecker.train(train.filter { !it.second }.map { it.first.second }, train.filter { it.second }.map { it.first.second })
        for ((x, isFake) in test) {
            val pred = m.probabilityFake(x.second) >= 0.5
            if (pred == isFake) correct++
            if (pred && isFake) tp++
            if (pred && !isFake) fp++
            if (!pred && isFake) fn++
        }
    }
    val acc = correct.toDouble() / all.size
    println("\n5-fold cross-validated accuracy: %.1f%%  (fakes caught %d/%d, real cards wrongly flagged %d/%d)"
        .format(acc * 100, tp, fake.size, fp, real.size))

    val model = BackChecker.train(real.map { it.second }, fake.map { it.second }, label = "${dir.name}: ${real.size} real, ${fake.size} fake")
        .copy(testAccuracy = Math.round(acc * 1000) / 1000.0)
    println("\nWeights (positive = pushes towards fake):")
    model.featureNames.zip(model.weights).sortedByDescending { abs(it.second) }.forEach { (n, w) -> println("  %-15s %+.3f".format(n, w)) }

    if (writeModel) {
        val out = File("core/src/main/resources/back_model.json")
        out.parentFile.mkdirs()
        out.writeText(Json { prettyPrint = true }.encodeToString(com.pokegrade.core.auth.BackModel.serializer(), model))
        println("\nWrote ${out.path} — rebuild the app to use it.")
    }
}

private fun variance(v: List<Double>): Double {
    val m = v.average()
    return v.sumOf { (it - m) * (it - m) } / v.size
}

// ----------------------------------------------------------------- grades

/** Photos with their real grade, from <dir>/labels.csv or <dir>/<grade>/ folders. */
private fun labelledPhotos(dir: File): List<Pair<File, Double>> {
    val csv = File(dir, "labels.csv")
    return if (csv.exists()) {
        csv.readLines().drop(1).mapNotNull { line ->
            val cols = line.split(',')
            val g = cols.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null
            File(dir, cols[0].trim()).takeIf { it.exists() }?.let { it to g }
        }
    } else {
        dir.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.flatMap { sub ->
            val g = sub.name.removePrefix("psa").substringAfterLast('-').toDoubleOrNull() ?: return@flatMap emptyList()
            images(sub).map { it to g }
        }
    }
}

private fun grades(dir: File, args: Array<String>) {
    fun opt(name: String) = args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    val labelled = labelledPhotos(dir)
    if (labelled.isEmpty()) { println("No labelled images found in $dir (use <grade>/ folders or labels.csv)."); return }

    val slabs = !args.contains("--raw")
    val samples = labelled.mapIndexed { i, (f, truth) ->
        if (i % 50 == 0) println("  ${i}/${labelled.size}…")
        val img = load(f)
        val r = img?.let { runCatching { if (slabs) gradeSlabPhoto(it) else CardGrader().grade(it) }.getOrNull() }
        GradedSample(f.relativeTo(dir).path, truth, r)
    }
    val acc = GradeAccuracy.of(samples)
    val title = opt("--title") ?: "Grading accuracy: ${dir.name}"
    val md = acc.toMarkdown(title)
    println(md)
    opt("--report")?.let { File(it).writeText(md); println("Report written to $it") }
    opt("--csv")?.let { path ->
        File(path).printWriter().use { w ->
            w.println("file,real,app,low,high,gradable,centering,corners,edges,surface,issues")
            samples.forEach { s ->
                val r = s.result
                val sub = r?.subGrades
                w.println(listOf(
                    s.name, s.truth, r?.overall ?: "", r?.gradeLow ?: "", r?.gradeHigh ?: "", s.gradable,
                    sub?.centering ?: "", sub?.corners ?: "", sub?.edges ?: "", sub?.surface ?: "",
                    "\"" + r?.reliabilityIssues.orEmpty().joinToString(" | ").replace("\"", "'") + "\"",
                ).joinToString(","))
            }
        }
        println("Per-photo results written to $path")
    }
}

/**
 * A photo of a slabbed card: the grading label sits above the card. Try the
 * whole photo, then with the top cut away in steps (where the label usually
 * is), and keep the first measurement that finds a clean card outline.
 */
private fun gradeSlabPhoto(img: RgbImage): GradeResult = gradeSlabArea(img).second

/** Like [gradeSlabPhoto], also returning the part of the photo the bounds refer to. */
private fun gradeSlabArea(img: RgbImage): Pair<RgbImage, GradeResult> {
    var first: Pair<RgbImage, GradeResult>? = null
    for (cut in listOf(0.0, 0.12, 0.2, 0.28)) {
        val top = (img.height * cut).toInt()
        val area = if (top == 0) img else img.crop(0, top, img.width, img.height)
        val r = CardGrader().grade(area)
        if (first == null) first = area to r
        if (r.reliable) return area to r
    }
    return first!!
}

// ----------------------------------------------------------------- crops

/** Card shape (63 x 88 mm), width / height. */
private const val CARD_ASPECT = 63.0 / 88.0

/**
 * Cuts the card out of each labelled photo with the app's own outline finder,
 * for training the grading model. Only photos with a clean outline and a
 * card-shaped crop are kept, so the slab label (which prints the grade) never
 * ends up in a training image.
 *
 *   crops <dir with labels.csv or <grade>/ folders> --out <dir> [--raw] [--size 560]
 *
 * Writes <out>/cards/<n>.jpg and <out>/crops.csv with the real grade and the
 * measured grade, so the trainer can compare against and blend with it.
 */
private fun crops(dir: File, args: Array<String>) {
    fun opt(name: String) = args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    val out = File(opt("--out") ?: "samples/crops")
    val height = opt("--size")?.toIntOrNull() ?: 560
    val width = (height * CARD_ASPECT).toInt()
    val slabs = !args.contains("--raw")
    val labelled = labelledPhotos(dir)
    if (labelled.isEmpty()) { println("No labelled images found in $dir."); return }
    File(out, "cards").mkdirs()
    var kept = 0
    val skipped = mutableMapOf<String, Int>()
    File(out, "crops.csv").printWriter().use { w ->
        w.println("file,grade,source,measured,measured_low,measured_high,centering,corners,edges,surface")
        labelled.forEachIndexed { i, (f, truth) ->
            if (i % 100 == 0) println("  $i/${labelled.size}…")
            val img = load(f) ?: run { skipped.merge("unreadable", 1, Int::plus); return@forEachIndexed }
            val (area, r) = runCatching { if (slabs) gradeSlabArea(img) else img to CardGrader().grade(img) }
                .getOrElse { skipped.merge("grader error", 1, Int::plus); return@forEachIndexed }
            val b = r.bounds
            val aspect = b.width.toDouble() / b.height.coerceAtLeast(1)
            when {
                !r.reliable -> { skipped.merge("no clean outline", 1, Int::plus); return@forEachIndexed }
                abs(aspect / CARD_ASPECT - 1) > 0.08 -> { skipped.merge("not card-shaped", 1, Int::plus); return@forEachIndexed }
                b.height < 200 -> { skipped.merge("card too small", 1, Int::plus); return@forEachIndexed }
            }
            // Bounds are in the straightened (and, for angled photos, flattened)
            // picture when the grader corrected it.
            val turned = if (r.tiltDegrees != 0.0) area.rotate(r.tiltDegrees) else area
            val upright = r.perspective?.let { turned.warp(it) } ?: turned
            val card = upright.crop(b.left, b.top, b.right, b.bottom).resize(width, height)
            val name = "cards/%05d.jpg".format(kept++)
            save(card, File(out, name))
            val s = r.subGrades
            w.println(listOf(name, truth, f.relativeTo(dir).path.replace(',', '_'), r.overall,
                r.gradeLow ?: r.overall, r.gradeHigh ?: r.overall, s.centering, s.corners, s.edges, s.surface).joinToString(","))
        }
    }
    println("Kept $kept of ${labelled.size} photos in $out" +
        if (skipped.isEmpty()) "" else " (skipped: " + skipped.entries.joinToString { "${it.value} ${it.key}" } + ")")
}

private fun save(img: RgbImage, f: File) {
    val bi = java.awt.image.BufferedImage(img.width, img.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
    bi.setRGB(0, 0, img.width, img.height, img.pixels, 0, img.width)
    ImageIO.write(bi, "jpg", f)
}
