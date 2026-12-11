package com.pokegrade.core.grading

import com.pokegrade.core.image.ColorMath
import com.pokegrade.core.image.PerspectiveFix
import com.pokegrade.core.image.Pt
import com.pokegrade.core.image.RgbImage
import com.pokegrade.core.image.warp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * On-device computer-vision grader.
 *
 * Works on a photo of a single card on a contrasting background, roughly
 * aligned with the camera guide frame. It measures the four things graders
 * look at — centering, corners, edges, surface — and maps them onto a
 * PSA-style 1–10 scale.
 *
 * Measurements are made on the card's printed border, which is a flat
 * colour on almost every Pokémon card (yellow, silver, or for some promos
 * black/blue). Anything that deviates from that colour near the outline is
 * treated as wear (whitening, chips, dings); anything that deviates inside
 * the border is treated as a surface defect (scratches, print lines, dents).
 */
class CardGrader(private val config: Config = Config()) {

    data class Config(
        /** Long side of the working image, in px. */
        val workingSize: Int = 1200,
        /** RGB distance from the border colour that counts as a defect. */
        val wearThreshold: Double = 62.0,
        val surfaceThreshold: Double = 48.0,
        /** Pokémon cards are 63 x 88 mm. */
        val cardAspect: Double = 63.0 / 88.0,
    )

    /**
     * @param manual the card outline (and optionally border widths) set by hand,
     *        in [photo]'s pixels. Skips the automatic outline search.
     */
    fun grade(photo: RgbImage, manual: ManualOutline? = null, straighten: Boolean = true): GradeResult {
        // A card lying a few degrees off straight is turned upright first, so the
        // outline search and border measurements see straight edges. Bounds in the
        // result are then in the turned picture ([GradeResult.tiltDegrees]).
        var img = normalize(photo)
        val tilt = if (straighten && manual == null) estimateTilt(img) else 0.0
        if (tilt != 0.0) img = img.rotate(tilt)
        // Photographed at an angle: flatten the card so its borders keep their true widths.
        val perspective = if (straighten && manual == null) estimatePerspective(img) else null
        if (perspective != null) img = img.warp(perspective)
        val notes = mutableListOf<String>()
        val k = img.width.toDouble() / photo.width
        fun sc(v: Int) = (v * k).roundToInt()

        val bounds = if (manual != null) {
            lastAspectError = 0.0
            lastCutOff = false
            notes += "Outline set by hand."
            manual.bounds.let { CardBounds(sc(it.left), sc(it.top), sc(it.right), sc(it.bottom)) }
                .let { CardBounds(it.left.coerceIn(0, img.width - 2), it.top.coerceIn(0, img.height - 2),
                    it.right.coerceIn(it.left + 2, img.width), it.bottom.coerceIn(it.top + 2, img.height)) }
        } else findCardBounds(img, notes)
        val cw = bounds.width.toDouble()

        estimateBackground(img, bounds)
        var sides = measureBorders(img, bounds)
        manual?.borders?.let { m ->
            sides = sides.copy(
                left = sides.left.copy(width = m.left * k), right = sides.right.copy(width = m.right * k),
                top = sides.top.copy(width = m.top * k), bottom = sides.bottom.copy(width = m.bottom * k),
            )
        }
        val centering = Centering(
            leftRatio = sides.left.width / max(1.0, sides.left.width + sides.right.width),
            topRatio = sides.top.width / max(1.0, sides.top.width + sides.bottom.width),
            borderLeftPx = sides.left.width.roundToInt(),
            borderRightPx = sides.right.width.roundToInt(),
            borderTopPx = sides.top.width.roundToInt(),
            borderBottomPx = sides.bottom.width.roundToInt(),
        )
        val minBorder = listOf(sides.left, sides.right, sides.top, sides.bottom).minOf { it.width }
        if (minBorder < cw * 0.012) {
            notes += "Couldn't find a clear border on one side — centering may be unreliable (full-art or borderless card?)."
        }

        val cornerWear = measureCorners(img, bounds, sides)
        val edgeWear = measureEdges(img, bounds, sides)
        val surface = measureSurface(img, bounds, sides)
        val quality = assessPhoto(img, bounds)

        val sub = SubGrades(
            centering = round1(centeringScore(centering.worstSkew())),
            corners = round1(wearScore(cornerWear.max() * 0.6 + cornerWear.average() * 0.4, CORNER_CURVE)),
            edges = round1(wearScore(edgeWear.max() * 0.5 + edgeWear.average() * 0.5, EDGE_CURVE)),
            surface = round1(wearScore(surface, SURFACE_CURVE)),
        )

        val overall = overallFrom(sub)

        if (sub.centering < 9) notes += "Centering ${centering.lrLabel()} L/R, ${centering.tbLabel()} T/B."
        cornerWear.forEachIndexed { i, w ->
            if (w > 0.06) notes += "${CORNER_NAMES[i]} corner shows wear/whitening."
        }
        edgeWear.forEachIndexed { i, w ->
            if (w > 0.05) notes += "${EDGE_NAMES[i]} edge shows whitening or chipping."
        }
        if (surface > 0.03) notes += "Possible scratches, print lines or marks on the surface."
        notes += quality.problems
        if (tilt != 0.0) notes += tiltNote(tilt)
        if (perspective != null) notes += perspectiveNote(perspective)
        if (backgroundIsLight) notes += "Light background: whitening right at the edges can't be told apart from the table. A dark surface gives a more accurate grade."

        // Refuse to give a confident grade when the measurements can't be trusted.
        val issues = mutableListOf<String>()
        if (lastAspectError > 0.06) {
            issues += "Couldn't find a clean card outline. Take the card out of any sleeve, toploader or case and lay it flat on a dark, plain surface."
        }
        if (lastCutOff) {
            issues += "The whole card isn't in the photo (or its edge couldn't be found), so the outline is inside the card. " +
                "Hold the phone further back so there's plain background on all four sides."
        } else if (manual?.borders == null && centering.worstSkew() > 0.85) {
            issues += "The measured centering (${centering.lrLabel()} L/R, ${centering.tbLabel()} T/B) is too far off to be real, " +
                "so the card's edge was probably missed. Use a dark, plain background with space around the card."
        }
        if (quality.cardFillRatio < 0.2) issues += "The card is too small in the photo."
        if (quality.sharpness < 25) issues += "The photo is too blurry to see wear."
        if (quality.glareRatio > 0.06) issues += "Too much glare on the card."
        if (sub.corners <= 3.0 && sub.edges <= 3.0) {
            issues += "Every corner and edge measured as damaged, which usually means a sleeve, glare or the background confused the measurement."
        }

        // Likely range: +/- half a grade, wider when the photo or setup adds doubt.
        var spread = 0.5
        if (quality.problems.isNotEmpty()) spread += 0.5
        if (backgroundIsLight) spread += 0.5
        if (issues.isNotEmpty()) spread += 1.0
        val low = (floor((overall - spread) * 2) / 2).coerceIn(1.0, 10.0)
        val high = (kotlin.math.ceil((overall + spread) * 2) / 2).coerceIn(1.0, 10.0)

        val defects = buildList {
            val corners = listOf(0.02 to 0.02, 0.98 to 0.02, 0.02 to 0.98, 0.98 to 0.98)
            cornerWear.forEachIndexed { i, w -> if (w > 0.03) add(Defect(corners[i].first, corners[i].second, "corner", round3(w))) }
            addAll(lastEdgeDefects)
            addAll(lastSurfaceDefects)
        }

        return GradeResult(
            defects = defects,
            gradeLow = low,
            gradeHigh = high,
            reliable = issues.isEmpty(),
            reliabilityIssues = issues,
            overall = overall,
            subGrades = sub,
            centering = centering,
            bounds = bounds,
            cornerWear = cornerWear.map(::round3),
            edgeWear = edgeWear.map(::round3),
            surfaceDefectRatio = round3(surface),
            photoQuality = quality,
            notes = notes,
            tiltDegrees = tilt,
            perspective = perspective,
        )
    }

    /** A card found in a photo: the cropped card and whether its outline looked right. */
    data class LocatedCard(val card: RgbImage, val bounds: CardBounds, val outlineOk: Boolean)

    /** Find and crop the card (used for backs, where no grading is needed). */
    fun locateCard(photo: RgbImage): LocatedCard {
        val img = normalize(photo).let { it.rotate(estimateTilt(it)) }.let { up -> estimatePerspective(up)?.let(up::warp) ?: up }
        val b = findCardBounds(img, mutableListOf())
        return LocatedCard(img.crop(b.left, b.top, b.right, b.bottom), b, lastAspectError <= 0.06 && !lastCutOff)
    }

    // ---------------------------------------------------------------- setup

    private fun normalize(photo: RgbImage): RgbImage {
        val long = max(photo.width, photo.height)
        if (long <= config.workingSize) return photo
        val s = config.workingSize.toDouble() / long
        return photo.resize((photo.width * s).roundToInt(), (photo.height * s).roundToInt())
    }

    // ---------------------------------------------------------- card bounds

    /** Strongest colour change between the neighbours of (x,y) along one axis. */
    private fun grad(img: RgbImage, x: Int, y: Int, horizontal: Boolean): Int {
        val a: Int
        val b: Int
        if (horizontal) {
            a = img.argb(max(0, x - 1), y); b = img.argb(min(img.width - 1, x + 1), y)
        } else {
            a = img.argb(x, max(0, y - 1)); b = img.argb(x, min(img.height - 1, y + 1))
        }
        val dr = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
        val dg = abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
        val db = abs((a and 0xFF) - (b and 0xFF))
        return max(dr, max(dg, db))
    }

    /**
     * How many degrees to turn [img] (see [RgbImage.rotate]) so the card in it is
     * upright, or 0 when it already is (within [TILT_MIN]) or no card is clear.
     *
     * A coarse search on a half-size copy tries a range of angles and keeps the
     * one where the outline search finds the most card-like rectangle; upright
     * wins unless another angle is clearly better. The exact angle then comes
     * from fitting straight lines to the card's edges.
     */
    fun estimateTilt(img: RgbImage): Double {
        val small = if (img.width > 700) img.resize(img.width / 2, img.height / 2) else img
        val upright = bestOutline(small).score
        var coarse = 0.0; var best = upright
        fun tryAngle(a: Double) {
            if (abs(a) > TILT_MAX) return
            val sc = bestOutline(small.rotate(a)).score
            if (sc > best) { best = sc; coarse = a }
        }
        TILT_STEPS.forEach(::tryAngle)
        if (coarse != 0.0 && best <= upright * TILT_MARGIN) coarse = 0.0
        if (coarse != 0.0) { val c = coarse; tryAngle(c - TILT_STEP / 2); tryAngle(c + TILT_STEP / 2) }

        // Small tilts barely change the coarse score, so the edges decide: fit them
        // around the best outline (upright or turned) and add what's left.
        // A turn is only used when straight card edges are confirmed at that angle.
        val turned = img.rotate(coarse)
        val outline = bestOutline(turned).bounds ?: return 0.0
        val fine = coarse + (edgeResidual(turned, outline) ?: return 0.0)
        return if (abs(fine) < TILT_MIN) 0.0 else Math.round(fine * 100) / 100.0
    }

    /**
     * The card in the (already upright) [img] photographed at an angle: its four
     * corners and the flattened picture to map them to, or null when the photo
     * is straight-on enough (opposite edges within [PERSPECTIVE_MIN] degrees of
     * parallel) or the four edges can't all be found as straight lines.
     */
    fun estimatePerspective(img: RgbImage): PerspectiveFix? {
        val b = bestOutline(img).bounds ?: return null
        val left = sideLine(img, true, b.left, b.top, b.bottom, outward = -1) ?: return null
        val right = sideLine(img, true, b.right - 1, b.top, b.bottom, outward = 1) ?: return null
        val top = sideLine(img, false, b.top, b.left, b.right, outward = -1) ?: return null
        val bottom = sideLine(img, false, b.bottom - 1, b.left, b.right, outward = 1) ?: return null
        fun deg(m: Double) = Math.toDegrees(kotlin.math.atan(m))
        val off = max(abs(deg(left.first) - deg(right.first)), abs(deg(top.first) - deg(bottom.first)))
        if (off < PERSPECTIVE_MIN || off > PERSPECTIVE_MAX) return null
        // Vertical sides are x = m*y + c, horizontal ones y = m*x + c.
        fun corner(v: Pair<Double, Double>, h: Pair<Double, Double>): Pt {
            val x = (v.first * h.second + v.second) / (1 - v.first * h.first)
            return Pt(x, h.first * x + h.second)
        }
        val tl = corner(left, top); val tr = corner(right, top)
        val br = corner(right, bottom); val bl = corner(left, bottom)
        val slack = 0.02 * max(img.width, img.height)
        if (listOf(tl, tr, br, bl).any { it.x < -slack || it.y < -slack || it.x > img.width + slack || it.y > img.height + slack }) return null
        fun len(a: Pt, c: Pt) = sqrt((a.x - c.x) * (a.x - c.x) + (a.y - c.y) * (a.y - c.y))
        // Keep the resolution of the nearer (longer) side; the card is 63 x 88.
        val ch = max(max(len(tl, bl), len(tr, br)), max(len(tl, tr), len(bl, br)) / config.cardAspect)
            .coerceAtMost(max(img.width, img.height) * 0.9)
        val cw = ch * config.cardAspect
        val margin = (ch * 0.07).roundToInt()
        return PerspectiveFix(tl, tr, br, bl, (cw + 2 * margin).roundToInt(), (ch + 2 * margin).roundToInt(), margin,
            Math.round(off * 10) / 10.0)
    }

    /**
     * A straight line along one side of the card near [line] (x for a vertical
     * side, y for a horizontal one), as (slope, intercept): x = m*y + c for a
     * vertical side, y = m*x + c for a horizontal one. At each sample the
     * outermost strong edge is taken (the card's own edge, not the border or art
     * frame inside it); a Theil–Sen fit then ignores stray points, and the side
     * is rejected unless most points lie on the line.
     */
    private fun sideLine(img: RgbImage, vertical: Boolean, line: Int, from: Int, to: Int, outward: Int): Pair<Double, Double>? {
        val n = 32
        val span = to - from
        val win = (span * (if (vertical) config.cardAspect else 1.0 / config.cardAspect) * 0.12).roundToInt().coerceIn(20, 160)
        val pts = ArrayList<Pair<Double, Double>>()
        for (i in 0 until n) {
            val a = (from + span * (0.08 + 0.84 * i / (n - 1))).toInt()
            val g = IntArray(2 * win + 1) { j ->
                val p = line + j - win
                if (vertical) { if (p in 1 until img.width - 1 && a in 0 until img.height) grad(img, p, a, true) else 0 }
                else { if (p in 1 until img.height - 1 && a in 0 until img.width) grad(img, a, p, false) else 0 }
            }
            val strongest = g.max()
            if (strongest < SIDE_EDGE) continue
            // Scan from outside in; the first clear edge is the card's outline.
            val order = if (outward > 0) g.indices.reversed() else g.indices
            val j = order.first { g[it] >= strongest * 0.6 }
            pts += a.toDouble() to (line + j - win).toDouble()
        }
        if (pts.size < n / 2) return null
        val slopes = ArrayList<Double>()
        for (x in pts.indices) for (y in x + 1 until pts.size) {
            val da = pts[y].first - pts[x].first
            if (da != 0.0) slopes += (pts[y].second - pts[x].second) / da
        }
        if (slopes.isEmpty()) return null
        val m = slopes.sorted()[slopes.size / 2]
        val c = pts.map { it.second - m * it.first }.sorted()[pts.size / 2]
        val inliers = pts.count { abs(it.second - (m * it.first + c)) <= 2.5 }
        return if (inliers >= pts.size * 0.6) m to c else null
    }

    /**
     * How far off straight the card's edges still are around [b] in [img], as the
     * extra degrees to turn it; null if too few edge points were found. Each side's
     * slope is a Theil–Sen fit (median of pairwise slopes), which ignores the odd
     * point that lands on the playmat; the answer is the median over the sides.
     */
    private fun edgeResidual(img: RgbImage, b: CardBounds): Double? {
        val n = 24
        val win = 14
        fun side(vertical: Boolean, line: Int, from: Int, to: Int): Double? {
            val pts = ArrayList<Pair<Double, Double>>()
            for (i in 0 until n) {
                val a = (from + (to - from) * (0.15 + 0.7 * i / (n - 1))).toInt()
                var bestG = 0; var bestP = 0
                for (d in -win..win) {
                    val p = line + d
                    val g = if (vertical) { if (p in 1 until img.width - 1) grad(img, p, a, true) else 0 }
                            else { if (p in 1 until img.height - 1) grad(img, a, p, false) else 0 }
                    if (g > bestG) { bestG = g; bestP = p }
                }
                if (bestG >= SIDE_EDGE) pts += a.toDouble() to bestP.toDouble()
            }
            if (pts.size < 8) return null
            val slopes = ArrayList<Double>()
            for (x in pts.indices) for (y in x + 1 until pts.size) {
                val da = pts[y].first - pts[x].first
                if (da != 0.0) slopes += (pts[y].second - pts[x].second) / da
            }
            val m = slopes.sorted()[slopes.size / 2]
            // A vertical side leaning right going down was turned anticlockwise:
            // turning clockwise by atan(m) undoes it. A horizontal side dropping
            // to the right was turned clockwise.
            return Math.toDegrees(kotlin.math.atan(m)) * (if (vertical) 1 else -1)
        }
        val est = listOfNotNull(
            side(true, b.left, b.top, b.bottom), side(true, b.right - 1, b.top, b.bottom),
            side(false, b.top, b.left, b.right), side(false, b.bottom - 1, b.left, b.right),
        ).sorted()
        if (est.size < 3) return null
        val med = if (est.size % 2 == 1) est[est.size / 2] else (est[est.size / 2 - 1] + est[est.size / 2]) / 2
        // The sides of a real card agree; scattered answers mean the edges weren't found.
        if (est.count { abs(it - med) <= 0.5 } < 3) return null
        return med.takeIf { abs(it) <= TILT_FIT_MAX }
    }

    private class Outline(val bounds: CardBounds?, val score: Double, val aspectErr: Double)

    /** The most card-like upright rectangle in [img] and its score (0 = none). */
    private fun bestOutline(img: RgbImage): Outline {
        val w = img.width
        val h = img.height
        val col = DoubleArray(w)
        for (x in 0 until w) {
            var s = 0.0
            var y = (h * 0.3).toInt()
            while (y < h * 0.7) { s += grad(img, x, y, true); y += 2 }
            col[x] = s
        }
        val row = DoubleArray(h)
        for (y in 0 until h) {
            var s = 0.0
            var x = (w * 0.3).toInt()
            while (x < w * 0.7) { s += grad(img, x, y, false); x += 2 }
            row[y] = s
        }
        val cs = smooth(col)
        val rs = smooth(row)

        // Candidate edges for each side, then pick the rectangle that is
        // strongest *and* shaped like a card (63:88). This skips the edges of
        // sleeves, toploaders and cases, and the inner border/art frame.
        val lc = peaks(cs, 0, (w * 0.45).toInt())
        val rc = peaks(cs, (w * 0.55).toInt(), w)
        val tc = peaks(rs, 0, (h * 0.45).toInt())
        val bc = peaks(rs, (h * 0.55).toInt(), h)

        // Whole-photo sums can't tell a card edge from a long line printed on a
        // playmat, so each card-shaped candidate is also checked locally: its sides
        // need an edge along them that stops at the corners.
        var best: CardBounds? = null
        var bestScore = 0.0
        var bestAspectErr = 1.0
        for (l in lc) for (r in rc) for (t in tc) for (bo in bc) {
            val bw = r.pos + 1 - l.pos
            val bh = bo.pos + 1 - t.pos
            if (bw < w * 0.3 || bh < h * 0.3) continue
            val err = abs(bw.toDouble() / bh - config.cardAspect) / config.cardAspect
            if (err > 0.15) continue
            val strength = (l.norm + r.norm + t.norm + bo.norm) / 4
            val area = bw.toDouble() * bh / (w.toDouble() * h)
            val shape = exp(-(err / 0.035) * (err / 0.035)) * sqrt(area)
            if (sqrt(strength) * shape <= bestScore) continue // can't win even with full local support
            val score = sqrt(strength) * shape * sideEvidence(img, l.pos, t.pos, r.pos, bo.pos)
            if (score > bestScore) {
                bestScore = score; bestAspectErr = err
                best = CardBounds(l.pos, t.pos, r.pos + 1, bo.pos + 1)
            }
        }
        return Outline(best, bestScore, bestAspectErr)
    }

    internal fun findCardBounds(img: RgbImage, notes: MutableList<String>): CardBounds {
        val w = img.width
        val h = img.height
        val found = bestOutline(img)
        val best = found.bounds
        val bestAspectErr = found.aspectErr
        var b = best ?: CardBounds(0, 0, w, h)
        lastAspectError = if (best == null) 1.0 else bestAspectErr
        lastCutOff = false
        // Printed detail outside the outline means it's inside the card: either the
        // photo is a tight scan whose edges are the card's edges, or the card runs
        // off the photo.
        if (best != null) {
            // A side counts only if the band just inside the outline is busy too. On a
            // whole card that band is the plain printed border, so a busy playmat
            // outside it doesn't mean the card is cut off.
            val inside = insideTexture(img, b)
            val busy = outsideTexture(img, b).withIndex()
                .count { (i, t) -> !t.isNaN() && t >= BUSY_OUTSIDE && !(inside[i] < PLAIN_BORDER) }
            if (busy >= 2) {
                val imageAspectErr = abs(w.toDouble() / h - config.cardAspect) / config.cardAspect
                if (imageAspectErr < 0.05 && photoEdgesAreBorder(img)) {
                    b = CardBounds(0, 0, w, h)
                    lastAspectError = imageAspectErr
                    notes += "The card fills the photo, so the photo's edges were taken as the card's edges."
                } else {
                    lastCutOff = true
                }
            }
        }
        val aspect = b.width.toDouble() / max(1, b.height)
        if (best == null) {
            notes += "Couldn't find the card's edges."
        } else if (bestAspectErr > 0.06) {
            notes += "Card outline looks skewed (aspect ${"%.2f".format(aspect)}). Hold the phone flat above the card."
        }
        return b
    }

    /**
     * Local evidence (0..1) that the rectangle with edges at columns [l], [r] and
     * rows [t], [b] is a card's outline: an edge along most of each side, and no
     * straight line carrying on past the corners (as a playmat's printed lines do).
     */
    private fun sideEvidence(img: RgbImage, l: Int, t: Int, r: Int, b: Int): Double {
        val w = img.width; val h = img.height
        val n = 32
        // Fraction of points along a side with a clear edge within 2 px of it.
        fun support(vertical: Boolean, line: Int, from: Int, to: Int): Double {
            var hit = 0
            for (i in 0 until n) {
                val a = from + (to - from) * (0.12 + 0.76 * i / (n - 1))
                var g = 0
                for (d in -2..2) {
                    val p = line + d
                    g = max(g, if (vertical) { if (p in 0 until w) grad(img, p, a.toInt(), true) else 0 }
                               else { if (p in 0 until h) grad(img, a.toInt(), p, false) else 0 })
                }
                if (g >= SIDE_EDGE) hit++
            }
            return hit.toDouble() / n
        }
        // How clearly a straight line carries on past both ends of a side: the
        // share of samples beyond the corner with a sharp colour change right on
        // the line. A printed playmat line shows in nearly all of them; artwork and
        // texture only now and then. 0 = nothing continues, 1 = a clear line.
        fun overrun(vertical: Boolean, line: Int, from: Int, to: Int): Double {
            if (line - 10 < 0 || line + 10 >= (if (vertical) w else h)) return 0.0
            val len = to - from
            val prof = IntArray(21)
            var worst = 0.0
            for (end in 0..1) {
                var count = 0; var hits = 0
                for (i in 0 until 16) {
                    val off = len * (0.05 + 0.12 * i / 15)
                    val a = (if (end == 0) from - off else to + off).toInt()
                    if (a < 0 || a >= (if (vertical) h else w)) continue
                    count++
                    for (k in -10..10) prof[k + 10] = if (vertical) grad(img, line + k, a, true) else grad(img, a, line + k, false)
                    val peak = (8..12).maxOf { prof[it] }
                    val base = ((0..4) + (16..20)).map { prof[it] }.sorted()[5]
                    if (peak >= SIDE_EDGE && peak >= base * 2) hits++
                }
                if (count >= 6) worst = max(worst, ((hits.toDouble() / count - 0.5) / 0.5).coerceIn(0.0, 1.0))
            }
            return worst
        }
        // Just inside a card's edge is its plain printed border; just inside the
        // artwork frame is busy artwork. Full-art cards are busy on every side, so
        // this only ranks candidates against each other.
        val plainAlong = PLAIN_BORDER * 0.7
        val cw = r - l
        val d0 = max(3, (cw * 0.013).roundToInt()); val d1 = max(d0 + 2, (cw * 0.024).roundToInt())
        fun plain(vertical: Boolean, line: Int, dir: Int, from: Int, to: Int): Double {
            var sum = 0.0; var count = 0
            for (i in 0 until 24) {
                val a = (from + (to - from) * (0.2 + 0.6 * i / 23)).toInt()
                var d = d0
                while (d <= d1) {
                    val p = line + dir * d
                    // Only the change along the side: artwork varies every way, but a
                    // scratch or print line running along the border doesn't.
                    if (vertical && p in 1 until w - 1) { sum += grad(img, p, a, false); count++ }
                    if (!vertical && p in 1 until h - 1) { sum += grad(img, a, p, true); count++ }
                    d += 2
                }
            }
            val t = if (count == 0) 0.0 else sum / count
            return 1.0 - PLAIN_WEIGHT * ((t - plainAlong) / plainAlong).coerceIn(0.0, 1.0)
        }
        // A side scores well with an edge along it, no line running on past the
        // corners, and a plain border inside it.
        val sides = listOf(
            (1 - SUPPORT_WEIGHT + SUPPORT_WEIGHT * support(true, l, t, b)) * (1 - 0.8 * overrun(true, l, t, b)) * plain(true, l, 1, t, b),
            (1 - SUPPORT_WEIGHT + SUPPORT_WEIGHT * support(true, r, t, b)) * (1 - 0.8 * overrun(true, r, t, b)) * plain(true, r, -1, t, b),
            (1 - SUPPORT_WEIGHT + SUPPORT_WEIGHT * support(false, t, l, r)) * (1 - 0.8 * overrun(false, t, l, r)) * plain(false, t, 1, l, r),
            (1 - SUPPORT_WEIGHT + SUPPORT_WEIGHT * support(false, b, l, r)) * (1 - 0.8 * overrun(false, b, l, r)) * plain(false, b, -1, l, r),
        )
        return sides.average() * 0.7 + sides.min() * 0.3
    }

    /**
     * How busy the photo is outside the outline on each side (left, top, right,
     * bottom): mean colour change per pixel, NaN where the strip is too thin to
     * judge. A table is plain; printed text or artwork outside the outline means
     * the outline is inside the card (the card runs off the photo).
     */
    internal fun outsideTexture(img: RgbImage, b: CardBounds): DoubleArray {
        val minStrip = max(4, (min(b.width, b.height) * 0.02).toInt())
        val gap = 3
        fun strip(x0: Int, y0: Int, x1: Int, y1: Int): Double {
            if (x1 - x0 < minStrip && y1 - y0 < minStrip) return Double.NaN
            if (x1 <= x0 || y1 <= y0) return Double.NaN
            var s = 0.0; var n = 0
            var y = y0
            while (y < y1) {
                var x = x0
                while (x < x1) { s += max(grad(img, x, y, true), grad(img, x, y, false)); n++; x += 2 }
                y += 2
            }
            return if (n == 0) Double.NaN else s / n
        }
        val w = img.width; val h = img.height
        // Only the middle 60% of each side, away from the corners.
        val mx0 = b.left + (b.width * 0.2).toInt(); val mx1 = b.right - (b.width * 0.2).toInt()
        val my0 = b.top + (b.height * 0.2).toInt(); val my1 = b.bottom - (b.height * 0.2).toInt()
        return doubleArrayOf(
            if (b.left - gap < minStrip) Double.NaN else strip(0, my0, b.left - gap, my1),
            if (b.top - gap < minStrip) Double.NaN else strip(mx0, 0, mx1, b.top - gap),
            if (w - b.right - gap < minStrip) Double.NaN else strip(b.right + gap, my0, w, my1),
            if (h - b.bottom - gap < minStrip) Double.NaN else strip(mx0, b.bottom + gap, mx1, h),
        )
    }

    /**
     * How busy the band just inside the outline is on each side (left, top,
     * right, bottom), in the same units as [outsideTexture]. On a whole card with
     * a border this band is the plain printed border.
     */
    internal fun insideTexture(img: RgbImage, b: CardBounds): DoubleArray {
        val d0 = max(2, (b.width * 0.006).roundToInt())
        val d1 = max(d0 + 2, (b.width * 0.026).roundToInt())
        fun strip(x0: Int, y0: Int, x1: Int, y1: Int): Double {
            var s = 0.0; var n = 0
            var y = max(1, y0)
            while (y < min(img.height - 1, y1)) {
                var x = max(1, x0)
                while (x < min(img.width - 1, x1)) { s += max(grad(img, x, y, true), grad(img, x, y, false)); n++; x += 2 }
                y += 2
            }
            return if (n == 0) Double.NaN else s / n
        }
        val mx0 = b.left + (b.width * 0.2).toInt(); val mx1 = b.right - (b.width * 0.2).toInt()
        val my0 = b.top + (b.height * 0.2).toInt(); val my1 = b.bottom - (b.height * 0.2).toInt()
        return doubleArrayOf(
            strip(b.left + d0, my0, b.left + d1, my1),
            strip(mx0, b.top + d0, mx1, b.top + d1),
            strip(b.right - d1, my0, b.right - d0, my1),
            strip(mx0, b.bottom - d1, mx1, b.bottom - d0),
        )
    }

    private data class Peak(val pos: Int, val norm: Double)

    /** Up to 8 strongest local maxima in [from, to), normalised to the window's max. */
    private fun peaks(p: DoubleArray, from: Int, to: Int): List<Peak> {
        if (to - from < 5) return emptyList()
        var mx = 0.0
        for (i in from until to) mx = max(mx, p[i])
        val mean = (from until to).sumOf { p[it] } / (to - from)
        if (mx <= 0 || mx < mean * 2.0) return emptyList()
        val found = (from + 1 until to - 1)
            .filter { p[it] >= p[it - 1] && p[it] >= p[it + 1] && p[it] >= mx * 0.25 && p[it] >= mean * 1.8 }
            .sortedByDescending { p[it] }
        val picked = mutableListOf<Int>()
        for (i in found) {
            if (picked.none { abs(it - i) < 4 }) picked += i
            if (picked.size == 8) break
        }
        return picked.map { Peak(it, p[it] / mx) }
    }

    /** Aspect error of the last detected outline (0 = perfect card shape). */
    private var lastAspectError = 0.0
    /** The last outline was inside the card: the card runs off the photo. */
    private var lastCutOff = false

    /**
     * True when a plain band runs along the middle of every photo edge, as on a
     * scan cropped to the card (the card's border). A photo that cuts through
     * the card's artwork or text has busy edges.
     */
    private fun photoEdgesAreBorder(img: RgbImage): Boolean {
        val w = img.width; val h = img.height
        val band = max(2, (min(w, h) * 0.012).toInt())
        fun spread(xs: IntProgression, ys: IntProgression): Double {
            val l = ArrayList<Double>()
            for (y in ys) for (x in xs) {
                val c = img.argb(x, y)
                l += 0.299 * ((c shr 16) and 0xFF) + 0.587 * ((c shr 8) and 0xFF) + 0.114 * (c and 0xFF)
            }
            if (l.size < 8) return 999.0
            val m = l.average()
            return sqrt(l.sumOf { (it - m) * (it - m) } / l.size)
        }
        val xs = (w * 0.2).toInt() until (w * 0.8).toInt() step 2
        val ys = (h * 0.2).toInt() until (h * 0.8).toInt() step 2
        val sides = listOf(
            spread(1 until band step 1, ys), spread(w - band until w - 1 step 1, ys),
            spread(xs, 1 until band step 1), spread(xs, h - band until h - 1 step 1),
        )
        return sides.all { it < 22 }
    }
    private var lastEdgeDefects: List<Defect> = emptyList()
    private var lastSurfaceDefects: List<Defect> = emptyList()

    private fun smooth(a: DoubleArray): DoubleArray = DoubleArray(a.size) { i ->
        var s = 0.0; var n = 0
        for (j in i - 2..i + 2) if (j in a.indices) { s += a[j]; n++ }
        s / n
    }

    // --------------------------------------------------------------- borders

    internal data class Side(
        val width: Double,
        val color: Int,
        val profile: List<Double>,
        /** Border colour in 12 segments along the side, to follow lighting gradients. */
        val local: List<Int> = emptyList(),
        /** Typical colour noise (90th percentile distance) in the clean border band. */
        val noise: Double = 0.0,
    ) {
        /** Border colour near position t (0..1) along the side. */
        fun refAt(t: Double): Int =
            if (local.isEmpty()) color else local[(t * local.size).toInt().coerceIn(0, local.size - 1)]
    }
    internal data class Sides(val left: Side, val right: Side, val top: Side, val bottom: Side) {
        val all get() = listOf(top, right, bottom, left)
    }

    /**
     * For each side, sample the border colour just inside the outline and
     * walk inward until the colour changes — that distance is the border width.
     */
    internal fun measureBorders(img: RgbImage, b: CardBounds): Sides {
        val cw = b.width.toDouble()
        val refFrom = max(2, (cw * 0.014).roundToInt())
        val refTo = max(refFrom + 2, (cw * 0.024).roundToInt())
        val maxDepth = (cw * 0.2).roundToInt()

        fun side(lines: Int, alongT: (t: Double, depth: Int) -> Int?, pixelAt: (line: Int, depth: Int) -> Int?): Side {
            val refSamples = ArrayList<Int>()
            for (l in 0 until lines) for (d in refFrom..refTo) pixelAt(l, d)?.let(refSamples::add)
            val ref = ColorMath.medianColor(refSamples)
            // Local colour per segment (covers the whole side, corners included).
            val segments = 12
            val local = (0 until segments).map { seg ->
                val samples = ArrayList<Int>()
                var t = seg.toDouble() / segments
                while (t < (seg + 1.0) / segments) {
                    for (d in refFrom..refTo) alongT(t, d)?.let(samples::add)
                    t += 0.005
                }
                if (samples.isEmpty()) ref else ColorMath.medianColor(samples)
            }
            // Noise: how far clean border pixels stray from their local colour.
            val dists = ArrayList<Double>()
            var tt = 0.1
            while (tt <= 0.9) {
                val lr = local[(tt * segments).toInt().coerceIn(0, segments - 1)]
                for (d in refFrom..refTo) alongT(tt, d)?.let { dists += ColorMath.distance(it, lr) }
                tt += 0.01
            }
            val noise = if (dists.isEmpty()) 0.0 else dists.sorted()[(dists.size * 0.9).toInt().coerceAtMost(dists.size - 1)]
            val widths = ArrayList<Double>()
            for (l in 0 until lines) {
                var run = 0
                var found = -1
                for (d in refFrom..maxDepth) {
                    val p = pixelAt(l, d) ?: break
                    if (ColorMath.distance(p, ref) > config.wearThreshold) {
                        run++
                        if (run >= 3) { found = d - 2; break }
                    } else run = 0
                }
                widths += if (found > 0) found.toDouble() else Double.NaN
            }
            val valid = widths.filter { !it.isNaN() }.sorted()
            val med = if (valid.isEmpty()) 0.0 else valid[valid.size / 2]
            return Side(med, ref, widths, local, noise)
        }

        val n = 48
        fun inRange(x: Int, y: Int) = x in 0 until img.width && y in 0 until img.height
        fun along(start: Int, len: Int, l: Int) = start + (len * (0.2 + 0.6 * l / (n - 1))).roundToInt()

        fun px(x: Int, y: Int) = if (inRange(x, y)) img.argb(x, y) else null
        val left = side(n, { t, d -> px(b.left + d, b.top + (b.height * t).toInt()) }) { l, d ->
            px(b.left + d, along(b.top, b.height, l))
        }
        val right = side(n, { t, d -> px(b.right - 1 - d, b.top + (b.height * t).toInt()) }) { l, d ->
            px(b.right - 1 - d, along(b.top, b.height, l))
        }
        val top = side(n, { t, d -> px(b.left + (b.width * t).toInt(), b.top + d) }) { l, d ->
            px(along(b.left, b.width, l), b.top + d)
        }
        val bottom = side(n, { t, d -> px(b.left + (b.width * t).toInt(), b.bottom - 1 - d) }) { l, d ->
            px(along(b.left, b.width, l), b.bottom - 1 - d)
        }
        return Sides(left, right, top, bottom)
    }

    // --------------------------------------------------------------- corners

    /** Returns wear 0..1 for TL, TR, BL, BR. */
    internal fun measureCorners(img: RgbImage, b: CardBounds, s: Sides): List<Double> {
        val cw = b.width.toDouble()
        val radius = cw * 0.048            // printed corner radius ~3 mm on a 63 mm card
        val margin = max(2.0, cw * 0.008)  // ignore the anti-aliased outline itself
        val patch = (cw * 0.09).roundToInt()

        data class Corner(
            val x0: Int, val y0: Int, val sx: Int, val sy: Int, val ref: Int,
            val depthX: Double, val depthY: Double, val thr: Double,
        )
        // Reference colour from the border segments next to each corner.
        fun cornerThr(a: Side, c: Side) = max(threshold(a), threshold(c))
        val corners = listOf(
            Corner(b.left, b.top, 1, 1, mix(s.left.refAt(0.04), s.top.refAt(0.04)), s.left.width, s.top.width, cornerThr(s.left, s.top)),
            Corner(b.right - 1, b.top, -1, 1, mix(s.right.refAt(0.04), s.top.refAt(0.96)), s.right.width, s.top.width, cornerThr(s.right, s.top)),
            Corner(b.left, b.bottom - 1, 1, -1, mix(s.left.refAt(0.96), s.bottom.refAt(0.04)), s.left.width, s.bottom.width, cornerThr(s.left, s.bottom)),
            Corner(b.right - 1, b.bottom - 1, -1, -1, mix(s.right.refAt(0.96), s.bottom.refAt(0.96)), s.right.width, s.bottom.width, cornerThr(s.right, s.bottom)),
        )
        return corners.map { c ->
            var worn = 0; var total = 0
            val bandX = max(margin + 2, c.depthX * 0.85)
            val bandY = max(margin + 2, c.depthY * 0.85)
            for (dy in 0 until patch) for (dx in 0 until patch) {
                val x = c.x0 + c.sx * dx
                val y = c.y0 + c.sy * dy
                if (x !in 0 until img.width || y !in 0 until img.height) continue
                // Distance inside the ideal rounded outline.
                val inside = insideRoundedCorner(dx + 0.5, dy + 0.5, radius)
                if (inside < 1.0) continue
                // Only look at the printed border, not the artwork.
                if (dx > bandX && dy > bandY) continue
                val p = img.argb(x, y)
                // Right at the outline the background bleeds in, so only
                // whitening counts there; further in, any big change does.
                val nearOutline = inside < margin * 2
                if (nearOutline && looksLikeBackground(p)) continue
                total++
                if (if (inside < margin) isWhitening(p, c.ref, c.thr) else isWear(p, c.ref, c.thr)) worn++
            }
            if (total == 0) 0.0 else worn.toDouble() / total
        }
    }

    /** Signed depth of a point inside a rounded-rectangle corner at the origin. */
    private fun insideRoundedCorner(dx: Double, dy: Double, r: Double): Double {
        return if (dx < r && dy < r) {
            r - sqrt((r - dx) * (r - dx) + (r - dy) * (r - dy))
        } else min(dx, dy)
    }

    private fun mix(a: Int, b: Int): Int = RgbImage.rgb(
        (((a shr 16) and 0xFF) + ((b shr 16) and 0xFF)) / 2,
        (((a shr 8) and 0xFF) + ((b shr 8) and 0xFF)) / 2,
        ((a and 0xFF) + (b and 0xFF)) / 2,
    )

    /**
     * Wear on a border = noticeably different from the border colour *and*
     * either lighter (whitening, the most common flaw) or a big shift
     * (chip / exposed background / dirt).
     */
    private fun isWear(p: Int, ref: Int, thr: Double = config.wearThreshold): Boolean {
        val d = ColorMath.distance(p, ref)
        if (d < thr) return false
        return isWhitening(p, ref, thr) || d > thr * 1.8
    }

    /** Wear threshold for a side: higher when the photo itself is noisy (grain, foil, uneven light). */
    private fun threshold(side: Side) = max(config.wearThreshold, side.noise * 2.0)

    /** Colour just outside the card, or null if the card fills the photo. */
    private var background: Int? = null
    private val backgroundIsLight: Boolean
        get() = background?.let { val h = ColorMath.hsv(it); h[2] > 0.62 && h[1] < 0.3 } ?: false

    /** Near the outline on a light table, a pale pixel may just be the table. */
    private fun looksLikeBackground(p: Int) =
        backgroundIsLight && background?.let { ColorMath.distance(p, it) < 70 } == true

    private fun estimateBackground(img: RgbImage, b: CardBounds) {
        val samples = ArrayList<Int>()
        for (d in 4..10) {
            var t = 0.1
            while (t <= 0.9) {
                val x = b.left + (b.width * t).toInt(); val y = b.top + (b.height * t).toInt()
                listOf(x to b.top - d, x to b.bottom - 1 + d, b.left - d to y, b.right - 1 + d to y).forEach { (px, py) ->
                    if (px in 0 until img.width && py in 0 until img.height) samples += img.argb(px, py)
                }
                t += 0.05
            }
        }
        background = if (samples.size > 40) ColorMath.medianColor(samples) else null
    }

    /** Paler than the border: lost colour without getting darker (or got clearly lighter). */
    private fun isWhitening(p: Int, ref: Int, thr: Double = config.wearThreshold): Boolean {
        if (ColorMath.distance(p, ref) < thr) return false
        val hp = ColorMath.hsv(p)
        val hr = ColorMath.hsv(ref)
        val washedOut = hr[1] > 0.3 && hp[1] < hr[1] * 0.6 && hp[2] >= hr[2] - 0.08
        val brighter = hp[2] > hr[2] + 0.08 && hp[1] < 0.25
        return washedOut || brighter
    }

    // ----------------------------------------------------------------- edges

    /** Wear 0..1 for top, right, bottom, left. */
    internal fun measureEdges(img: RgbImage, b: CardBounds, s: Sides): List<Double> {
        val cw = b.width.toDouble()
        val margin = max(2, (cw * 0.008).roundToInt())
        val band = max(3, (cw * 0.016).roundToInt())

        val edgeDefects = mutableListOf<Defect>()
        fun strip(side: Side, place: (t: Double) -> Pair<Double, Double>, sample: (along: Double, depth: Int) -> Pair<Int, Int>): Double {
            var worn = 0; var total = 0
            val segWorn = IntArray(10); val segTotal = IntArray(10)
            var t = 0.1
            while (t <= 0.9) {
                val seg = ((t - 0.1) / 0.8 * 10).toInt().coerceIn(0, 9)
                for (d in 1 until min(margin + band, max(margin + 1, (side.width * 0.8).toInt()))) {
                    val (x, y) = sample(t, d)
                    if (x !in 0 until img.width || y !in 0 until img.height) continue
                    val p = img.argb(x, y)
                    if (d < margin * 2 && looksLikeBackground(p)) continue
                    total++
                    segTotal[seg]++
                    val ref = side.refAt(t)
                    val thr = threshold(side)
                    if (if (d < margin) isWhitening(p, ref, thr) else isWear(p, ref, thr)) { worn++; segWorn[seg]++ }
                }
                t += 0.004
            }
            for (i in 0 until 10) {
                val w = if (segTotal[i] == 0) 0.0 else segWorn[i].toDouble() / segTotal[i]
                if (w > 0.08) {
                    val (px, py) = place(0.1 + 0.08 * (i + 0.5))
                    edgeDefects += Defect(px, py, "edge", round3(w))
                }
            }
            val whitening = if (total == 0) 0.0 else worn.toDouble() / total
            // Chips/dents make the border width jump around; a straight
            // trend is just perspective, so measure residuals around a line fit.
            val irregular = profileIrregularity(side.profile) / max(1.0, side.width)
            return min(1.0, whitening + max(0.0, irregular - 0.08) * 0.5)
        }

        val top = strip(s.top, { t -> t to 0.01 }) { t, d -> (b.left + (b.width * t).toInt()) to (b.top + d) }
        val right = strip(s.right, { t -> 0.99 to t }) { t, d -> (b.right - 1 - d) to (b.top + (b.height * t).toInt()) }
        val bottom = strip(s.bottom, { t -> t to 0.99 }) { t, d -> (b.left + (b.width * t).toInt()) to (b.bottom - 1 - d) }
        val left = strip(s.left, { t -> 0.01 to t }) { t, d -> (b.left + d) to (b.top + (b.height * t).toInt()) }
        lastEdgeDefects = edgeDefects
        return listOf(top, right, bottom, left)
    }

    private fun profileIrregularity(profile: List<Double>): Double {
        val pts = profile.mapIndexedNotNull { i, v -> if (v.isNaN()) null else i.toDouble() to v }
        if (pts.size < 8) return 0.0
        val mx = pts.sumOf { it.first } / pts.size
        val my = pts.sumOf { it.second } / pts.size
        val sxx = pts.sumOf { (it.first - mx) * (it.first - mx) }
        val slope = if (sxx == 0.0) 0.0 else pts.sumOf { (it.first - mx) * (it.second - my) } / sxx
        val residuals = pts.map { abs(it.second - (my + slope * (it.first - mx))) }.sorted()
        return residuals[residuals.size / 2] // median absolute residual
    }

    // --------------------------------------------------------------- surface

    /** Fraction of border-area pixels with scratches/marks. */
    internal fun measureSurface(img: RgbImage, b: CardBounds, s: Sides): Double {
        val cw = b.width.toDouble()
        val inset = max(3, (cw * 0.022).roundToInt())
        var bad = 0; var total = 0

        val surfaceDefects = mutableListOf<Defect>()
        fun scan(side: Side, place: (t: Double) -> Pair<Double, Double>, sample: (along: Double, depth: Int) -> Pair<Int, Int>) {
            val maxD = (side.width * 0.8).toInt()
            if (maxD <= inset) return
            // Collect colour distance and sharpness for the whole band, then judge
            // against this photo's own noise level so camera grain isn't a "scratch".
            val dists = ArrayList<Double>()
            val laps = ArrayList<Double>()
            val segs = ArrayList<Int>()
            var t = 0.12
            while (t <= 0.88) {
                val seg = ((t - 0.12) / 0.76 * 8).toInt().coerceIn(0, 7)
                for (d in inset until maxD) {
                    val (x, y) = sample(t, d)
                    if (x !in 1 until img.width - 1 || y !in 1 until img.height - 1) continue
                    segs += seg
                    dists += ColorMath.distance(img.argb(x, y), side.refAt(t))
                    laps += abs(4 * img.luma(x, y) - img.luma(x - 1, y) - img.luma(x + 1, y) -
                        img.luma(x, y - 1) - img.luma(x, y + 1))
                }
                t += 0.004
            }
            if (laps.isEmpty()) return
            val lapNoise = laps.sorted()[(laps.size * 0.75).toInt()]
            val lapThr = max(40.0, lapNoise * 2.5)
            val distThr = max(config.surfaceThreshold, side.noise * 2.2)
            val segBad = IntArray(8); val segTotal = IntArray(8)
            for (i in laps.indices) {
                total++
                segTotal[segs[i]]++
                if (dists[i] > distThr || laps[i] > lapThr) { bad++; segBad[segs[i]]++ }
            }
            for (i in 0 until 8) {
                val r = if (segTotal[i] == 0) 0.0 else segBad[i].toDouble() / segTotal[i]
                if (r > 0.12) {
                    val (px, py) = place(0.12 + 0.095 * (i + 0.5))
                    surfaceDefects += Defect(px, py, "surface", round3(r))
                }
            }
        }
        scan(s.top, { t -> t to 0.03 }) { t, d -> (b.left + (b.width * t).toInt()) to (b.top + d) }
        scan(s.right, { t -> 0.97 to t }) { t, d -> (b.right - 1 - d) to (b.top + (b.height * t).toInt()) }
        scan(s.bottom, { t -> t to 0.97 }) { t, d -> (b.left + (b.width * t).toInt()) to (b.bottom - 1 - d) }
        scan(s.left, { t -> 0.03 to t }) { t, d -> (b.left + d) to (b.top + (b.height * t).toInt()) }
        lastSurfaceDefects = surfaceDefects
        return if (total == 0) 0.0 else bad.toDouble() / total
    }

    // ---------------------------------------------------------- photo check

    internal fun assessPhoto(img: RgbImage, b: CardBounds): PhotoQuality {
        val card = img.crop(b.left, b.top, b.right, b.bottom)
        val small = if (card.width > 500) card.resize(500, max(1, card.height * 500 / card.width)) else card
        val l = small.lumaArray()
        val w = small.width
        val h = small.height
        var sum = 0.0; var sumSq = 0.0; var n = 0
        var glare = 0
        var bright = 0.0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val lap = 4 * l[i] - l[i - 1] - l[i + 1] - l[i - w] - l[i + w]
            sum += lap; sumSq += lap * lap; n++
            bright += l[i]
            val p = small.pixels[i]
            if (((p shr 16) and 0xFF) > 245 && ((p shr 8) and 0xFF) > 245 && (p and 0xFF) > 245) glare++
        }
        val mean = sum / max(1, n)
        val sharp = sumSq / max(1, n) - mean * mean
        val brightness = bright / max(1, n)
        val glareRatio = glare.toDouble() / max(1, n)
        val fill = (b.width.toDouble() * b.height) / (img.width.toDouble() * img.height)

        val problems = mutableListOf<String>()
        if (sharp < 40) problems += "Photo looks blurry — hold steady and tap to focus."
        if (brightness < 60) problems += "Photo is too dark — add more light."
        if (brightness > 225) problems += "Photo is over-exposed."
        if (glareRatio > 0.03) problems += "Glare detected — tilt the light or card slightly to remove reflections."
        if (fill < 0.3) problems += "Card is small in the frame — move the camera closer."
        return PhotoQuality(
            sharpness = round1(sharp),
            brightness = round1(brightness),
            glareRatio = round3(glareRatio),
            cardFillRatio = round3(fill),
            acceptable = problems.isEmpty(),
            problems = problems,
        )
    }

    // ---------------------------------------------------------------- scales

    companion object {
        val CORNER_NAMES = listOf("Top-left", "Top-right", "Bottom-left", "Bottom-right")
        val EDGE_NAMES = listOf("Top", "Right", "Bottom", "Left")
        /** Outside-the-outline texture that means printed card detail, not a table (wood ≈ 7, playmat ≈ 8, card print 15+). */
        internal const val BUSY_OUTSIDE = 12.0
        /** Tilts tried when straightening a card, in degrees, then refined to a quarter degree. */
        /** Opposite edges closer to parallel than this (degrees) are left alone. */
        private const val PERSPECTIVE_MIN = 0.8
        /** Beyond this the edges are probably not the card's: don't warp. */
        private const val PERSPECTIVE_MAX = 25.0
        private const val TILT_STEP = 1.5
        private const val TILT_MAX = 7.5
        private val TILT_STEPS = listOf(-1.5, 1.5, -3.0, 3.0, -4.5, 4.5, -6.0, 6.0, -7.5, 7.5)
        /** A tilted outline must score this much better than upright to be used. */
        private const val TILT_MARGIN = 1.1
        /** Smaller tilts are left alone: they don't upset the measurements. */
        private const val TILT_MIN = 0.75
        /** Most the edge fit may add to the coarse angle. */
        private const val TILT_FIT_MAX = 2.5
        /** Colour step that counts as an edge when checking a candidate outline's sides. */
        private const val SIDE_EDGE = 28
        /** How much a candidate side loses when it has no plain border inside it, or patchy edge support. */
        private const val PLAIN_WEIGHT = 0.7
        private const val SUPPORT_WEIGHT = 0.8
        /** Below this, the band inside the outline is a plain border. */
        internal const val PLAIN_BORDER = 9.0

        /** PSA front-centering tolerances: (worst side share → grade). */
        private val CENTERING_CURVE = listOf(
            0.50 to 10.0, 0.55 to 10.0, 0.60 to 9.0, 0.65 to 8.0, 0.70 to 7.0,
            0.80 to 6.0, 0.85 to 5.0, 0.90 to 3.0, 1.0 to 1.0,
        )
        private val CORNER_CURVE = listOf(
            0.0 to 10.0, 0.015 to 9.5, 0.04 to 8.5, 0.08 to 7.0, 0.15 to 5.0, 0.3 to 3.0, 0.5 to 1.0,
        )
        private val EDGE_CURVE = listOf(
            0.0 to 10.0, 0.012 to 9.5, 0.035 to 8.5, 0.07 to 7.0, 0.14 to 5.0, 0.28 to 3.0, 0.5 to 1.0,
        )
        private val SURFACE_CURVE = listOf(
            0.0 to 10.0, 0.01 to 9.5, 0.03 to 8.5, 0.06 to 7.0, 0.12 to 5.0, 0.25 to 3.0, 0.45 to 1.0,
        )

        /** Note shown when a photo was turned upright before grading. */
        fun perspectiveNote(p: PerspectiveFix) =
            "The photo was taken at an angle (about ${"%.0f".format(p.degrees)}° between opposite edges); " +
                "the card was flattened before measuring. Straight above the card is still best."

        fun tiltNote(tilt: Double) = "The card was ${"%.1f".format(abs(tilt))}° off straight; the photo was turned upright before measuring."

        fun centeringScore(worstSkew: Double) = interpolate(CENTERING_CURVE, worstSkew)

        /** Weighted average, capped near the weakest attribute, in half-grade steps. */
        fun overallFrom(sub: SubGrades): Double {
            val weighted = sub.centering * 0.25 + sub.corners * 0.30 + sub.edges * 0.25 + sub.surface * 0.20
            val lowest = minOf(sub.centering, sub.corners, sub.edges, sub.surface)
            // A card can't grade much higher than its weakest attribute.
            return (floor(min(weighted, lowest + 1.0) * 2) / 2).coerceIn(1.0, 10.0)
        }

        /**
         * Fold wear on the card's back into the front grade. Graders look at both
         * sides; the back mostly matters through corners, edges and surface (the
         * back's centering tolerance is loose, so it isn't used here).
         */
        fun combineWithBack(front: GradeResult, back: GradeResult): GradeResult {
            if (!back.reliable) return front
            val f = front.subGrades
            val b = back.subGrades
            // Back wear counts, but slightly less than the same wear on the front.
            val sub = SubGrades(
                centering = f.centering,
                corners = round1(min(f.corners, b.corners + 0.5)),
                edges = round1(min(f.edges, b.edges + 0.5)),
                surface = round1(min(f.surface, b.surface + 0.5)),
            )
            // Shift by what the back changes, so a grade blended with the
            // trained model (not just the measurements) keeps that blend.
            val shift = overallFrom(sub) - overallFrom(f)
            val overall = (front.overall + shift).coerceIn(1.0, 10.0)
            val notes = front.notes.toMutableList()
            notes += "Back: corners ${b.corners}, edges ${b.edges}, surface ${b.surface}."
            if (shift < 0) notes += "Wear on the back lowers the grade by ${-shift}."
            return front.copy(
                overall = overall,
                subGrades = sub,
                notes = notes,
                gradeLow = front.gradeLow?.let { (it + shift).coerceIn(1.0, 10.0) },
                gradeHigh = front.gradeHigh?.let { (it + shift).coerceIn(1.0, 10.0) },
                includesBack = true,
            )
        }
        private fun wearScore(v: Double, curve: List<Pair<Double, Double>>) = interpolate(curve, v)

        private fun interpolate(curve: List<Pair<Double, Double>>, v: Double): Double {
            if (v <= curve.first().first) return curve.first().second
            for (i in 1 until curve.size) {
                val (x1, y1) = curve[i]
                if (v <= x1) {
                    val (x0, y0) = curve[i - 1]
                    return y0 + (y1 - y0) * (v - x0) / (x1 - x0)
                }
            }
            return curve.last().second
        }

        private fun round1(v: Double) = Math.round(v * 10) / 10.0
        private fun round3(v: Double) = Math.round(v * 1000) / 1000.0
    }
}
