package com.pokegrade.app.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Help
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Style
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.FlipToBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.RadioButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.pokegrade.app.AiState
import com.pokegrade.app.MainViewModel
import com.pokegrade.app.SearchState
import com.pokegrade.app.PsaState
import com.pokegrade.core.catalog.CARD_LANGUAGES
import com.pokegrade.core.grading.Grader
import com.pokegrade.core.grading.GraderScales
import com.pokegrade.core.grading.SlabLabel
import com.pokegrade.app.UploadState
import com.pokegrade.app.data.LabelType
import com.pokegrade.app.data.ScanLabel
import com.pokegrade.app.analysis.Analysis
import com.pokegrade.app.analysis.EnglishMatch
import com.pokegrade.core.auth.CheckStatus
import com.pokegrade.core.auth.Verdict
import com.pokegrade.core.grading.GradeResult
import com.pokegrade.core.pricing.PriceEstimator
import com.pokegrade.core.pricing.PriceLinks
import com.pokegrade.core.pricing.GradingFees
import com.pokegrade.core.pricing.GradingWorthCalculator
import com.pokegrade.core.pricing.GradingWorth
import com.pokegrade.core.pricing.EnglishNames

private val GOOD = Color(0xFF16A34A)
private val WARN = Color(0xFFD97706)
private val BAD = Color(0xFFDC2626)

@Composable
fun ResultScreen(a: Analysis, vm: MainViewModel) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(top = 24.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Results", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            IconButton(onClick = vm::openCollection) { Icon(Icons.Default.Style, "My cards") }
            IconButton(onClick = vm::openSettings) { Icon(Icons.Default.Settings, "Settings") }
        }
        Header(a, vm)
        SearchDialog(vm)
        a.slab?.let { SlabCard(it, vm) }
        GradeCard(a.grade, inSlab = a.slab != null, a = a, onAdjust = if (a.workingPhoto != null && a.slab == null) vm::openAdjust else null)
        AuthenticityCard(a, vm)
        PriceCard(a, vm)
        a.englishMatch?.let { EnglishVersion(it, vm) }
        WorthGradingCard(a, vm)
        CollectionCard(vm)
        if (vm.canTrackCurrent) TestSetCard(vm)
        AiCard(vm)
        if (vm.dataset.available && vm.shareScans) LabelCard(vm, a.slab)
        OcrDebug(a)
        Button(onClick = vm::scanAnother, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.CameraAlt, null); Spacer(Modifier.width(8.dp)); Text("Scan another card")
        }
        Text(
            "Grades and authenticity are estimates from a single photo of the front. " +
                "Only a professional grading company (PSA, BGS, CGC) can certify a card.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 24.dp),
        )
    }
}

@Composable
private fun Header(a: Analysis, vm: MainViewModel) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(
            a.cardBitmap.asImageBitmap(), "Your card",
            Modifier.width(110.dp).height(154.dp).clip(RoundedCornerShape(6.dp)),
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            val c = a.card
            if (c != null) {
                Text(c.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("${c.set.name} · #${c.number}/${c.set.printedTotal ?: "?"}", style = MaterialTheme.typography.bodyMedium)
                if (c.id.startsWith("mtg:")) {
                    Text("Magic: The Gathering" + (c.subtypes.firstOrNull()?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
                if (c.language != "en") {
                    Text("${CARD_LANGUAGES[c.language] ?: c.language} card", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
                c.rarity?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            } else {
                Text(a.text.name ?: "Unknown card", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                a.text.name?.let { EnglishNames.translate(it) }?.takeIf { it != a.text.name }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium)
                }
                Text(a.lookupError ?: "No database match found.", style = MaterialTheme.typography.bodySmall, color = WARN)
            }
            a.pictureMatch?.let { hit ->
                Text("Recognised from the picture (${hit.percent}% match)" +
                    (if (a.card == null || a.card.name != hit.entry.name) ": ${hit.entry.name} · ${hit.entry.setName} #${hit.entry.number}" else ""),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            a.aiId?.let { id ->
                Text("Identified by AI" + (if (id.englishName.isNotBlank() && id.englishName != (a.card?.name ?: id.printedName)) ": ${id.englishName}" else ""),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            TextButton(onClick = vm::openSearch) {
                Icon(Icons.Default.Search, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Search for the card")
            }
            IdentifyWithAi(a, vm)
            if (a.candidates.size > 1) {
                Box {
                    TextButton(onClick = { menu = true }) { Text("Other close matches (${a.candidates.size - 1})") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        a.candidates.forEach { cand ->
                            DropdownMenuItem(
                                text = { Text("${cand.name} — ${cand.set.name} #${cand.number}") },
                                leadingIcon = {
                                    AsyncImage(cand.images.small, null, Modifier.size(width = 30.dp, height = 42.dp))
                                },
                                onClick = { menu = false; vm.chooseCard(cand) },
                            )
                        }
                    }
                }
            }
        }
        a.card?.images?.small?.let {
            AsyncImage(it, "Official card", Modifier.width(70.dp).height(98.dp).clip(RoundedCornerShape(4.dp)))
        }
    }
}

@Composable
private fun GradeCard(g: GradeResult, inSlab: Boolean = false, a: Analysis, onAdjust: (() -> Unit)? = null) {
    Section(if (inSlab) "App's own measurement (through the slab)" else "Condition grade") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(84.dp).clip(RoundedCornerShape(12.dp))
                    .background(if (g.reliable) gradeColor(g.overall) else Color.Gray),
                contentAlignment = Alignment.Center,
            ) {
                Text(if (g.reliable) fmtGrade(g.overall) else "?", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(16.dp))
            Column {
                if (g.reliable) {
                    Text(g.label(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    g.rangeLabel()?.let { Text("Likely $it", style = MaterialTheme.typography.bodyMedium) }
                    Text(if (g.includesBack) "Front and back" else "Front only · scan the back for a fuller grade",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Centering ${g.centering.lrLabel()} L/R · ${g.centering.tbLabel()} T/B", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(if (inSlab) "Not measurable through the slab" else "Couldn't grade this photo",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(if (inSlab) "Plastic and glare hide edge wear; the label grade above is the official one"
                        else "Retake it to get a grade", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (!g.reliable) {
            Spacer(Modifier.height(8.dp))
            g.reliabilityIssues.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium, color = WARN) }
            Spacer(Modifier.height(8.dp))
            Text("Measurements below are low-confidence:", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onAdjust != null) {
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = onAdjust) {
                Icon(Icons.Default.Tune, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
                Text(if (a.manual != null) "Outline set by hand · adjust again" else "Outline or centering off? Adjust it")
            }
        }
        Spacer(Modifier.height(12.dp))
        SubGrade("Centering", g.subGrades.centering)
        SubGrade("Corners", g.subGrades.corners)
        SubGrade("Edges", g.subGrades.edges)
        SubGrade("Surface", g.subGrades.surface)
        if (g.notes.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            g.notes.forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
        }
        if (g.reliable) CompanyEstimates(g)
        DefectMap(a, g)
    }
}

/** The grade printed on the slab label. */
@Composable
private fun SlabCard(slab: SlabLabel, vm: MainViewModel) {
    Section("Graded slab") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(84.dp).clip(RoundedCornerShape(12.dp))
                    .background(slab.grade?.let { gradeColor(it) } ?: Color.Gray),
                contentAlignment = Alignment.Center,
            ) {
                Text(slab.grade?.let { GraderScales.fmt(it) } ?: "?", color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(16.dp))
            Column {
                Text(slab.summary, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                slab.certNumber?.let { Text("Cert #$it", style = MaterialTheme.typography.bodySmall) }
                slab.description.takeIf { it.isNotEmpty() }?.let {
                    Text(it.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        PsaPanel(vm)
        val ctx = LocalContext.current
        val url = slab.certNumber?.let { cert -> slab.grader?.certUrl(cert) }
        if (url != null) {
            TextButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }) {
                Text("Verify cert on ${slab.grader?.displayName}")
            }
        } else {
            Text("Read from the label. Check the cert on the grader's website to confirm the slab is genuine.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The card photo(s) with markers where wear or marks were found. */
@Composable
private fun DefectMap(a: Analysis, g: GradeResult) {
    val front = (a.frontGrade ?: g).defects
    val back = a.back?.grade?.defects.orEmpty()
    if (front.isEmpty() && back.isEmpty()) return
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) {
        Text(if (open) "Hide where" else "Show where (${front.size + back.size} spot${if (front.size + back.size == 1) "" else "s"})")
    }
    if (!open) return
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        MarkedImage(a.cardBitmap, front, "Front", Modifier.weight(1f))
        a.back?.let { MarkedImage(it.bitmap, back, "Back", Modifier.weight(1f)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 4.dp)) {
        Legend(BAD, "Corner"); Legend(WARN, "Edge"); Legend(Color(0xFF3B82F6), "Surface")
    }
}

@Composable
private fun MarkedImage(bitmap: android.graphics.Bitmap, defects: List<com.pokegrade.core.grading.Defect>, label: String, modifier: Modifier) {
    Column(modifier) {
        Box(Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)) {
            Image(bitmap.asImageBitmap(), label, Modifier.fillMaxSize())
            Canvas(Modifier.fillMaxSize()) {
                defects.forEach { d ->
                    val color = when (d.kind) { "corner" -> BAD; "edge" -> WARN; else -> Color(0xFF3B82F6) }
                    val r = size.minDimension * (0.035f + 0.08f * d.severity.toFloat().coerceAtMost(1f))
                    val c = androidx.compose.ui.geometry.Offset(d.x.toFloat() * size.width, d.y.toFloat() * size.height)
                    drawCircle(color.copy(alpha = 0.25f), r, c)
                    drawCircle(color, r, c, style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
                }
            }
        }
        Text("$label · ${defects.size} spot${if (defects.size == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Legend(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).clip(androidx.compose.foundation.shape.CircleShape).background(color))
        Spacer(Modifier.width(4.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

/** PSA's record for a slab: verification and population. */
@Composable
private fun PsaPanel(vm: MainViewModel) {
    when (val s = vm.psa) {
        PsaState.Idle -> {}
        PsaState.NoToken -> Text(
            "Add a PSA access token in Settings to verify this cert and see how many copies PSA has graded.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        PsaState.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)); Text("Checking with PSA…")
        }
        is PsaState.Failed -> {
            Text(s.message, color = WARN, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { vm.checkPsa(force = true) }) { Text("Retry PSA check") }
        }
        is PsaState.Done -> {
            val c = s.cert
            if (!c.found) {
                Text("PSA has no record of cert ${c.cert}.", color = BAD, fontWeight = FontWeight.SemiBold)
            } else {
                Text("✓ PSA record: ${c.cardGrade ?: "graded"}", color = GOOD, fontWeight = FontWeight.SemiBold)
                Text(c.description, style = MaterialTheme.typography.bodySmall)
                if (c.population != null) {
                    Text(
                        "Population: ${"%,d".format(c.population)} at this grade · ${"%,d".format(c.populationHigher ?: 0)} higher" +
                            (c.popTotal?.let { " · ${"%,d".format(it)} graded in total" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (c.popByGrade.isNotEmpty()) {
                    Text(
                        c.popByGrade.entries.filter { it.value > 0 }.take(8).joinToString(" · ") { "${it.key}: ${"%,d".format(it.value)}" },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** The estimate as each grading company would likely print it. */
@Composable
private fun CompanyEstimates(g: GradeResult) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text(if (open) "Hide grading companies" else "Estimate by grading company") }
    if (!open) return
    Grader.entries.filter { it != Grader.OTHER }.forEach { gr ->
        val e = GraderScales.estimate(g, gr)
        Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
            Column(Modifier.weight(1f)) {
                Text(gr.displayName, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                e.subgrades?.let { s ->
                    Text(
                        "C ${GraderScales.fmt(s.centering)} · Co ${GraderScales.fmt(s.corners)} · E ${GraderScales.fmt(s.edges)} · S ${GraderScales.fmt(s.surface)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            Text(e.label, fontWeight = FontWeight.Bold, color = gradeColor(e.grade))
        }
    }
    Text(
        "Each company has its own standards; these are estimates from the same measurements.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SubGrade(name: String, v: Double) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(84.dp), style = MaterialTheme.typography.bodyMedium)
        LinearProgressIndicator(
            progress = { (v / 10.0).toFloat() },
            modifier = Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)),
            color = gradeColor(v),
        )
        Text(fmtGrade(v), Modifier.width(44.dp).padding(start = 8.dp), fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun AuthenticityCard(a: Analysis, vm: MainViewModel) {
    val r = a.authenticity
    val (color, icon) = when (r.verdict) {
        Verdict.LIKELY_AUTHENTIC -> GOOD to Icons.Default.CheckCircle
        Verdict.SUSPICIOUS -> WARN to Icons.Default.Warning
        Verdict.LIKELY_FAKE -> BAD to Icons.Default.Error
        Verdict.INCONCLUSIVE -> Color.Gray to Icons.Default.Help
    }
    Section("Real or fake?") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = color, modifier = Modifier.size(36.dp))
            Spacer(Modifier.width(10.dp))
            Column {
                Text(r.verdict.label, color = color, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Confidence ${(r.confidence * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(8.dp))
        r.checks.forEach { c ->
            val (ci, cc) = statusIcon(c.status)
            Row(Modifier.padding(vertical = 3.dp)) {
                Icon(ci, null, tint = cc, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(c.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(c.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        BackSection(a, vm)
        Spacer(Modifier.height(6.dp))
        Text(
            "Also try at home: real cards have a black layer inside (shine a phone light through — fakes glow evenly).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Offers AI recognition when the card wasn't found (or doesn't look right). */
@Composable
private fun IdentifyWithAi(a: Analysis, vm: MainViewModel) {
    val busy = vm.identifying
    when {
        busy != null -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(busy, style = MaterialTheme.typography.bodySmall)
        }
        a.aiId != null -> {}
        !vm.settings.hasAi -> if (a.card == null) {
            Text("Add an Anthropic API key in Settings to identify cards from the picture.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> TextButton(onClick = vm::identifyWithAi) {
            Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp))
            Text(if (a.card == null) "Identify with AI" else "Wrong card? Identify with AI")
        }
    }
    vm.identifyError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = WARN) }
}

/** The English printing of a foreign card, with its price as a reference. */
@Composable
private fun EnglishVersion(m: EnglishMatch, vm: MainViewModel) {
    Section("English version") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(m.card.images.small, "English card", Modifier.width(56.dp).height(78.dp).clip(RoundedCornerShape(4.dp)))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(m.card.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("${m.card.set.name} · #${m.card.number}", style = MaterialTheme.typography.bodySmall)
                Text("Artwork match ${(m.similarity * 100).toInt()}%", style = MaterialTheme.typography.bodySmall,
                    color = if (m.similarity >= 0.72) GOOD else WARN)
            }
            m.price?.estimatedValueUsd?.let {
                Column(horizontalAlignment = Alignment.End) {
                    Text("$" + PriceEstimator.fmt(it), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Text("English price", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Foreign prints often sell for a different amount than the English one; use this as a reference, " +
                "not the value of your card.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = { vm.chooseCard(m.card) }) { Text("Use the English card instead") }
    }
}

@Composable
private fun PriceCard(a: Analysis, vm: MainViewModel) {
    val card = a.card
    Section("Market value") {
        if (card == null || a.price == null) {
            Text(
                "No database price for this card. Check what it sells for on these marketplaces " +
                    "(\"eBay sold\" shows real completed sales).",
                style = MaterialTheme.typography.bodyMedium,
            )
            MarketplaceLinks(a)
            return@Section
        }
        if (a.authenticity.verdict == Verdict.LIKELY_FAKE) {
            Text("This card looks fake — a counterfeit has no collector value. Price shown is for a genuine copy.", color = BAD, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(6.dp))
        }
        // A slabbed card is valued as that slab: the label's grade and grader.
        val label = a.slab?.takeIf { it.grade != null }
        val slab = label != null || vm.showSlabValue
        val grade = label?.grade ?: if (a.grade.reliable) a.grade.overall else null
        var slabGrader by remember(label) { mutableStateOf(label?.grader ?: Grader.PSA) }
        val p = remember(card.id, grade, slab, slabGrader) {
            PriceEstimator.estimate(card, grade, gradedSlab = slab && grade != null, grader = slabGrader)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    p.estimatedValueUsd?.let { "$" + PriceEstimator.fmt(it) } ?: "—",
                    fontSize = 32.sp, fontWeight = FontWeight.Bold,
                )
                p.estimatedRangeUsd?.let {
                    Text("Range $${PriceEstimator.fmt(it.first)} – $${PriceEstimator.fmt(it.second)}", style = MaterialTheme.typography.bodySmall)
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(if (slab) "Graded slab" else "Raw card", style = MaterialTheme.typography.labelMedium)
                Switch(checked = slab && grade != null, enabled = grade != null, onCheckedChange = { vm.showSlabValue = it })
            }
        }
        if (slab && grade != null) GraderPicker(slabGrader, { slabGrader = it }, includeOther = false)
        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Spacer(Modifier.height(8.dp))
        p.rawMarketUsd?.let { PriceRow("Near-mint market (${p.variant ?: "?"})", "$" + PriceEstimator.fmt(it)) }
        p.rawLowUsd?.let { PriceRow("TCGplayer low", "$" + PriceEstimator.fmt(it)) }
        p.rawHighUsd?.let { PriceRow("TCGplayer high", "$" + PriceEstimator.fmt(it)) }
        p.cardmarketTrendEur?.let { PriceRow("Cardmarket trend", "€" + PriceEstimator.fmt(it)) }
        if (p.source == "Cardmarket") {
            Text("No TCGplayer listing for this printing; value converted from Cardmarket (EUR).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        p.updatedAt?.let { PriceRow("Prices updated", it) }
        Spacer(Modifier.height(6.dp))
        Text(p.explanation, style = MaterialTheme.typography.bodySmall)
        val history by produceState(emptyList<com.pokegrade.core.pricing.PriceSeries>(), card.id) {
            value = vm.priceHistory(card)
        }
        if (history.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text("Price history", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            CardPriceChart(history, p.variant)
        }
        val ctx = LocalContext.current
        p.tcgplayerUrl?.let { url ->
            TextButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }) { Text("View on TCGplayer") }
        }
        Text("Compare recent sales:", style = MaterialTheme.typography.labelMedium)
        MarketplaceLinks(a)
    }
}

/** Is it worth paying to grade this card? Per company, after fees, shipping and selling costs. */
@Composable
private fun WorthGradingCard(a: Analysis, vm: MainViewModel) {
    val g = a.grade
    var editing by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }
    fun evaluate(c: com.pokegrade.core.catalog.TcgCard) = GradingWorthCalculator.evaluate(
        c, g.overall, g.gradeLow ?: g.overall, g.gradeHigh ?: g.overall,
        fees = vm.settings.gradingFees,
        shippingPerCardUsd = vm.settings.shippingPerCard,
        sellingFeeRate = vm.settings.sellingFeePercent / 100,
    )
    // Use the card's own prices; if it has none, the English version's.
    val (results, usedEnglish) = remember(a.card?.id, a.englishMatch?.card?.id, g.overall, g.gradeLow, g.gradeHigh, vm.feesVersion) {
        val own = a.card?.let { evaluate(it) }.orEmpty()
        val english = a.englishMatch?.card
        if (own.isEmpty() && english != null && g.reliable) evaluate(english) to true else own to false
    }
    val reason = when {
        a.slab != null -> "This card is already graded."
        !g.reliable -> "The photo couldn't be graded reliably, so there's no grade to work from. Retake it on a dark, plain surface without glare."
        a.card == null && a.englishMatch == null -> "The card wasn't found in the database, so there's no market price to compare grading costs against."
        results.isEmpty() -> "There's no market price for this card in the database, so grading costs can't be compared. Check the eBay sold prices above."
        else -> null
    }
    if (reason != null) {
        Section("Worth grading?") { Text(reason, style = MaterialTheme.typography.bodySmall) }
        return
    }
    Section("Worth grading?") {
        if (usedEnglish) {
            Text("Based on the English version's price; foreign prints can sell for more or less.",
                style = MaterialTheme.typography.bodySmall, color = WARN)
        }
        val best = results.first()
        val (color, headline) = when (best.verdict) {
            GradingWorth.Verdict.WORTH_IT -> GOOD to "Yes, with ${Grader.fromCode(best.grader)?.displayName ?: best.grader}"
            GradingWorth.Verdict.BORDERLINE -> WARN to "Borderline: only just pays with ${Grader.fromCode(best.grader)?.displayName ?: best.grader}"
            GradingWorth.Verdict.NOT_WORTH_IT -> BAD to "No: grading costs more than it adds"
        }
        Text(headline, color = color, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Text(
            "Likely grade ${g.rangeLabel() ?: GraderScales.fmt(g.overall)}. Raw it nets about $${PriceEstimator.fmt(best.rawNetUsd)} after selling fees.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(8.dp))
        (if (showAll) results else results.take(3)).forEach { r ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(Grader.fromCode(r.grader)?.displayName ?: r.grader, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Slab ≈ $${PriceEstimator.fmt(r.gradedNetUsd)} · worst case $${PriceEstimator.fmt(r.worstCaseNetUsd)} · cost $${PriceEstimator.fmt(r.costUsd)}" +
                            if (!r.fee.confirmed) " (fee is a guess)" else "",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    r.warning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = WARN) }
                }
                val c = when (r.verdict) {
                    GradingWorth.Verdict.WORTH_IT -> GOOD
                    GradingWorth.Verdict.BORDERLINE -> WARN
                    GradingWorth.Verdict.NOT_WORTH_IT -> BAD
                }
                Text((if (r.expectedGainUsd >= 0) "+" else "−") + "$" + PriceEstimator.fmt(kotlin.math.abs(r.expectedGainUsd)),
                    color = c, fontWeight = FontWeight.Bold)
            }
        }
        Row {
            if (results.size > 3) TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "Show fewer" else "All ${results.size} graders") }
            TextButton(onClick = { editing = true }) { Text("Edit fees & costs") }
        }
        Text(
            "Gain = expected slab sale − raw sale − grading fee − shipping, after ${GraderScales.fmt(vm.settings.sellingFeePercent)}% selling fees. " +
                "Fees as of ${GradingFees.AS_OF}; slab values are rough multipliers, not sales data.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (editing) FeesDialog(vm) { editing = false }
}

/** A money or percent amount as typed into a field: exact, with a point ("39.99", "13"). */
private fun amountText(v: Double): String =
    java.math.BigDecimal.valueOf(v).setScale(2, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()

/** Keep digits and one decimal mark; a comma (used in many countries) counts as the point. */
private fun amountInput(v: String, max: Int): String {
    val t = v.replace(',', '.').filter { it.isDigit() || it == '.' }
    val dot = t.indexOf('.')
    return (if (dot < 0) t else t.substring(0, dot + 1) + t.substring(dot + 1).replace(".", "")).take(max)
}

@Composable
private fun AmountField(value: String, onChange: (String) -> Unit, label: String, max: Int, supporting: String? = null) {
    OutlinedTextField(
        value, { onChange(amountInput(it, max)) },
        label = { Text(label) },
        supportingText = supporting?.let { { Text(it) } },
        isError = value.isNotEmpty() && value.toDoubleOrNull() == null,
        singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun FeesDialog(vm: MainViewModel, onDone: () -> Unit) {
    val fees = remember { vm.settings.gradingFees.map { it to mutableStateOf(amountText(it.feeUsd)) } }
    var ship by remember { mutableStateOf(amountText(vm.settings.shippingPerCard)) }
    var sell by remember { mutableStateOf(amountText(vm.settings.sellingFeePercent)) }
    fun save() {
        vm.saveGradingCosts(
            fees.map { (fee, text) ->
                text.value.toDoubleOrNull()?.let { v -> if (v == fee.feeUsd) fee else fee.copy(feeUsd = v, confirmed = true) } ?: fee
            },
            ship.toDoubleOrNull() ?: vm.settings.shippingPerCard,
            sell.toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: vm.settings.sellingFeePercent,
        )
        onDone()
    }
    AlertDialog(
        // Closing with Back or a tap outside keeps the edits; only Cancel throws them away.
        onDismissRequest = ::save,
        title = { Text("Grading fees & costs") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Per-card fee for each company's cheapest tier. Check their current price list before submitting.",
                    style = MaterialTheme.typography.bodySmall)
                AmountField(ship, { ship = it }, "Shipping & insurance per card ($)", 9)
                AmountField(sell, { sell = it }, "Selling fees (%)", 6)
                fees.forEach { (fee, text) ->
                    AmountField(text.value, { text.value = it }, "${fee.grader} fee ($)" + if (!fee.confirmed) " – guess" else "", 9,
                        fee.note.takeIf { it.isNotBlank() })
                }
            }
        },
        confirmButton = { Button(onClick = ::save) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onClick = { vm.resetGradingFees(); onDone() }) { Text("Reset fees") }
                TextButton(onClick = onDone) { Text("Cancel") }
            }
        },
    )
}

/** Add the scanned card to the user's collection. */
@Composable
private fun CollectionCard(vm: MainViewModel) {
    val rec = vm.scans.firstOrNull { it.id == vm.currentRecordId }
    Section("My collection") {
        if (rec?.inCollection == true) {
            Text("In \"${rec.binder}\"" + (if (rec.quantity > 1) " × ${rec.quantity}" else "") + ".", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = vm::openCollection) { Text("Open my cards") }
            return@Section
        }
        var binder by remember { mutableStateOf(vm.binders.first()) }
        var qty by remember { mutableStateOf(1) }
        Text("Saved to your scan history. Add it to a binder to track its value.", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(binder, { binder = it.take(40) }, label = { Text("Binder") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (vm.binders.size > 1) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                vm.binders.forEach { b -> FilterChip(selected = binder == b, onClick = { binder = b }, label = { Text(b) }) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Quantity", Modifier.weight(1f))
            TextButton(onClick = { if (qty > 1) qty-- }) { Text("−") }
            Text("$qty")
            TextButton(onClick = { qty++ }) { Text("+") }
        }
        Button(onClick = { vm.addToCollection(binder, qty) }, enabled = rec != null) { Text("Add to collection") }
    }
}

/** Keep this raw card's photo before it goes off for grading, to compare with its real grade later. */
@Composable
private fun TestSetCard(vm: MainViewModel) {
    val rec = vm.currentRecord
    Section("Sending it to be graded?") {
        if (rec?.tracked == true) {
            Text(
                if (rec.real != null) "In your test set. Real grade: ${rec.real.company} ${GraderScales.fmt(rec.real.grade)}."
                else "In your test set. When it comes back, enter its real grade to see how close the app was.",
                style = MaterialTheme.typography.bodyMedium,
            )
            TextButton(onClick = vm::openTestSet) { Text("Open test set") }
            return@Section
        }
        Text(
            "Track it in your test set. The app keeps this photo and its grade; when the card comes back from " +
                "PSA, CGC or another company, enter the real grade to see how accurate the app is on your cards.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(Modifier.height(6.dp))
        Button(onClick = vm::trackCurrent, enabled = rec != null) { Text("Track this card") }
    }
}

/** What the text readers saw, for troubleshooting misreads. */
@Composable
private fun OcrDebug(a: Analysis) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = !open }) { Text(if (open) "Hide text the app read" else "Show text the app read") }
    if (open) {
        Text(
            "Name: ${a.text.name ?: "—"} · HP: ${a.text.hp ?: "—"} · Number: ${a.text.number ?: "—"}/${a.text.setTotal ?: "—"} · " +
                "Language: ${a.text.languages.joinToString()}",
            style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
        )
        Text(a.text.allText.lines().distinct().joinToString(" | "), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Buttons that open marketplace searches for this card (sold listings first). */
@Composable
private fun MarketplaceLinks(a: Analysis) {
    val ctx = LocalContext.current
    val english = a.englishMatch?.card?.name ?: a.aiId?.englishName?.takeIf { it.isNotBlank() }
        ?: a.pictureMatch?.takeIf { a.card == null }?.entry?.name
    val query = remember(a.card?.id, a.text, a.slab, english) { PriceLinks.query(a.text, a.card, a.slab, english) }
    Text("Searching for: $query", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PriceLinks.links(query).forEach { link ->
            OutlinedButton(onClick = { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link.url))) }) { Text(link.label) }
        }
    }
}

@Composable
private fun LabelCard(vm: MainViewModel, slab: SlabLabel?) {
    Section("Help improve PokéGrade") {
        when (val u = vm.upload) {
            is UploadState.Done -> { Text("Uploaded. Thanks!", color = GOOD); return@Section }
            UploadState.Uploading -> { Row { CircularProgressIndicator(Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Uploading…") }; return@Section }
            is UploadState.Failed -> Text(u.message, color = BAD)
            UploadState.Idle -> {}
        }
        Text(
            "Only upload if you know the answer from outside the app. Your label is what the app learns from.",
            style = MaterialTheme.typography.bodySmall,
        )
        // A slab label we could read fills in the form.
        var type by remember(slab) { mutableStateOf<LabelType?>(if (slab != null) LabelType.GRADED_SLAB else null) }
        var company by remember(slab) { mutableStateOf(slab?.grader ?: Grader.PSA) }
        var otherName by remember { mutableStateOf("") }
        var grade by remember(slab) { mutableStateOf(slab?.grade?.let { GraderScales.fmt(it) }.orEmpty()) }
        var cert by remember(slab) { mutableStateOf(slab?.certNumber.orEmpty()) }
        LabelType.entries.forEach { t ->
            Row(Modifier.fillMaxWidth().clickable { type = t }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = type == t, onClick = { type = t })
                Column {
                    Text(t.title, fontWeight = FontWeight.SemiBold)
                    Text(t.description, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (type == LabelType.GRADED_SLAB) {
            GraderPicker(company, { company = it }, includeOther = true)
            if (company == Grader.OTHER) {
                OutlinedTextField(otherName, { otherName = it.take(30) }, label = { Text("Company name") }, singleLine = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(grade, { grade = it.filter { ch -> ch.isDigit() || ch == '.' }.take(4) },
                    label = { Text("Grade") }, singleLine = true, modifier = Modifier.width(100.dp))
                OutlinedTextField(cert, { cert = it.filter { ch -> ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' }.uppercase().take(20) },
                    label = { Text("Cert number") }, singleLine = true, modifier = Modifier.weight(1f))
            }
        }
        val g = grade.toDoubleOrNull()
        val ready = when (type) {
            null -> false
            LabelType.GRADED_SLAB -> g != null && g in 1.0..10.0 && cert.length >= 4 &&
                (company != Grader.OTHER || otherName.isNotBlank())
            else -> true
        }
        Button(
            enabled = ready,
            onClick = {
                val t = type ?: return@Button
                vm.uploadScan(
                    if (t == LabelType.GRADED_SLAB) {
                        ScanLabel(t, company.name, g, cert, otherName.takeIf { company == Grader.OTHER })
                    } else ScanLabel(t),
                )
            },
        ) { Text("Upload to dataset") }
    }
}

@Composable
internal fun GraderPicker(selected: Grader, onSelect: (Grader) -> Unit, includeOther: Boolean) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) { Text("Grader: ${selected.displayName}") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            Grader.entries.filter { includeOther || it != Grader.OTHER }.forEach { gr ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(gr.displayName, fontWeight = FontWeight.SemiBold)
                            Text(gr.note, style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    onClick = { onSelect(gr); open = false },
                )
            }
        }
    }
}

@Composable
private fun BackSection(a: Analysis, vm: MainViewModel) {
    val back = a.back
    if (back == null) {
        OutlinedButton(onClick = vm::scanBack, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.FlipToBack, null); Spacer(Modifier.width(8.dp)); Text("Scan the back too")
        }
        Text(
            "Fake backs are often a lighter or purple-tinted blue, or blurry.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Image(back.bitmap.asImageBitmap(), "Card back", Modifier.width(56.dp).height(78.dp).clip(RoundedCornerShape(4.dp)))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Back scanned", fontWeight = FontWeight.SemiBold)
            Text("Back checks are included in the result above.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = vm::scanBack) { Text("Rescan back") }
        }
    }
    val hasRef = remember(vm.referenceVersion) { vm.settings.referenceBack != null }
    TextButton(onClick = vm::saveBackAsReference) {
        Text(if (hasRef) "This card is genuine: replace my reference back" else "This card is genuine: save as my reference back")
    }
}

@Composable
private fun SearchDialog(vm: MainViewModel) {
    val s = vm.search as? SearchState.Open ?: return
    AlertDialog(
        onDismissRequest = vm::closeSearch,
        confirmButton = { TextButton(onClick = vm::closeSearch) { Text("Close") } },
        title = { Text("Search for the card") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        s.query, vm::updateQuery,
                        label = { Text("Card name") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = vm::runSearch) { Icon(Icons.Default.Search, "Search") }
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CARD_LANGUAGES.forEach { (code, label) ->
                        FilterChip(selected = s.language == code, onClick = { vm.updateSearchLanguage(code) }, label = { Text(label) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                when {
                    s.loading -> CircularProgressIndicator(Modifier.size(24.dp))
                    s.error != null -> Text(s.error, color = WARN, style = MaterialTheme.typography.bodySmall)
                }
                LazyColumn(Modifier.height(360.dp)) {
                    items(s.results, key = { it.id }) { b ->
                        Row(
                            Modifier.fillMaxWidth().clickable { vm.pickSearchResult(b) }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AsyncImage(b.smallImage, null, Modifier.width(44.dp).height(62.dp))
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(b.name, fontWeight = FontWeight.SemiBold)
                                Text("${b.id.substringBeforeLast('-')} · #${b.localId}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        },
    )
}

@Composable
private fun PriceRow(k: String, v: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(k, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Text(v, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun AiCard(vm: MainViewModel) {
    Section("AI second opinion") {
        if (!vm.settings.hasAi) {
            Text(
                "Add your Anthropic API key in Settings to have Claude's vision model inspect the card " +
                    "and compare it with the official scan.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = vm::openSettings) { Text("Open Settings") }
            return@Section
        }
        when (val s = vm.ai) {
            AiState.Idle -> OutlinedButton(onClick = vm::runAi) { Text("Ask Claude to inspect this card") }
            AiState.Running -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Inspecting… this can take up to a minute.")
            }
            is AiState.Failed -> {
                Text(s.message, color = BAD)
                TextButton(onClick = vm::runAi) { Text("Retry") }
            }
            is AiState.Done -> {
                val r = s.result
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(gradeColor(r.overallGrade)),
                        contentAlignment = Alignment.Center,
                    ) { Text(fmtGrade(r.overallGrade), color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(GradeResult.gradeLabel(r.overallGrade), fontWeight = FontWeight.Bold)
                        val (txt, col) = when (r.authenticity) {
                            "likely_authentic" -> "Likely authentic" to GOOD
                            "likely_fake" -> "Likely fake" to BAD
                            "suspicious" -> "Suspicious" to WARN
                            else -> "Inconclusive" to Color.Gray
                        }
                        Text("$txt (${(r.authenticityConfidence * 100).toInt()}%)", color = col)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Centering ${fmtGrade(r.centering)} · Corners ${fmtGrade(r.corners)} · Edges ${fmtGrade(r.edges)} · Surface ${fmtGrade(r.surface)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(r.summary, style = MaterialTheme.typography.bodyMedium)
                (r.conditionNotes + r.authenticityNotes).forEach { Text("• $it", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

private fun statusIcon(s: CheckStatus): Pair<ImageVector, Color> = when (s) {
    CheckStatus.PASS -> Icons.Default.CheckCircle to GOOD
    CheckStatus.WARN -> Icons.Default.Warning to WARN
    CheckStatus.FAIL -> Icons.Default.Error to BAD
    CheckStatus.SKIPPED -> Icons.Default.Help to Color.Gray
}

private fun gradeColor(g: Double) = when {
    g >= 9 -> GOOD
    g >= 7 -> Color(0xFF65A30D)
    g >= 5 -> WARN
    else -> BAD
}

private fun fmtGrade(g: Double) = if (g % 1.0 == 0.0) g.toInt().toString() else "%.1f".format(g)
