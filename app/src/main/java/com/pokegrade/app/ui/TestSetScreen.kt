package com.pokegrade.app.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.pokegrade.app.MainViewModel
import com.pokegrade.app.data.ScanRecord
import com.pokegrade.core.grading.Grader
import com.pokegrade.core.grading.GraderScales
import com.pokegrade.core.grading.RawTestSet
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Raw cards photographed before they were sent for grading. Once the real
 * grades are entered, shows how close the app was: the fairest accuracy test,
 * since the app saw the same raw card the grading company did.
 */
@Composable
fun TestSetScreen(vm: MainViewModel) {
    val items = vm.testSet
    var entering by remember { mutableStateOf<ScanRecord?>(null) }
    var removing by remember { mutableStateOf<ScanRecord?>(null) }
    val context = LocalContext.current

    Column(Modifier.fillMaxSize().padding(top = 28.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = vm::closeTestSet) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Grading test set", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        }
        LazyColumn(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { Summary(vm, items) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::regradeTestSet, enabled = vm.testSetBusy == null && items.isNotEmpty()) {
                        Text("Re-grade all")
                    }
                    OutlinedButton(
                        onClick = {
                            vm.exportTestSet { uri ->
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/zip"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(send, "Share test set"))
                            }
                        },
                        enabled = vm.testSetBusy == null && items.any { it.real != null },
                    ) { Text("Export") }
                }
                (vm.testSetBusy ?: vm.testSetMessage)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                }
            }
            if (items.isEmpty()) {
                item {
                    Text(
                        "No cards yet. Before you send raw cards off for grading, scan each one on a dark, plain surface " +
                            "and tap \"Track this card\" on its results. When the grades come back, enter them here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
            items(items, key = { it.id }) { r -> TrackedCard(vm, r, onEnter = { entering = r }, onRemove = { removing = r }) }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    entering?.let { r -> RealGradeDialog(vm, r) { entering = null } }
    removing?.let { r ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove from test set?") },
            text = { Text("Deletes the kept photos of ${r.name} and its real grade. The scan stays in your history.") },
            confirmButton = { TextButton(onClick = { vm.untrack(r.id); removing = null }) { Text("Remove") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Summary(vm: MainViewModel, items: List<ScanRecord>) {
    val entries = items.map { RawTestSet.Entry(it.photo, it.name, it.setName, it.number, it.prediction, it.real) }
    val acc = RawTestSet.accuracy(entries)
    val waiting = items.count { it.real == null }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text("${items.size} cards · $waiting waiting for a grade", style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(8.dp))
            if (acc == null || acc.gradable == 0) {
                Text(
                    if (acc == null) "Accuracy shows here once you enter real grades."
                    else "None of the graded cards had a photo the app could grade reliably.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                return@Column
            }
            fun pct(v: Double) = "${(v * 100).roundToInt()}%"
            Text("Within 1 grade: ${pct(acc.withinOne)}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                "Exact ${pct(acc.exact)} · within 0.5 ${pct(acc.withinHalf)} · real grade in the app's range ${pct(acc.rangeHit)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Average error %.2f grades · the app grades %s".format(
                    acc.meanAbsError,
                    when {
                        abs(acc.bias) < 0.25 -> "about right on average"
                        acc.bias > 0 -> "%.1f too high on average".format(acc.bias)
                        else -> "%.1f too low on average".format(-acc.bias)
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Based on ${acc.gradable} of ${acc.photos} graded cards" +
                    (if (acc.photos > acc.gradable) " (the rest had photos the app couldn't grade reliably)" else "") +
                    ". Grades from other companies are compared on the same 1–10 scale." +
                    (if (acc.gradable < 20) " A few dozen cards give a much steadier figure." else ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TrackedCard(vm: MainViewModel, r: ScanRecord, onEnter: () -> Unit, onRemove: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(vm.thumbnail(r), r.name, Modifier.width(54.dp).height(75.dp).clip(RoundedCornerShape(4.dp)))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(r.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                listOfNotNull(r.setName, r.number).joinToString(" · ").takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val p = r.prediction
                Text(
                    when {
                        p == null -> "App: no grade"
                        !p.reliable -> "App: ~${GraderScales.fmt(p.overall)} (photo not reliable)"
                        p.low == p.high -> "App: ${GraderScales.fmt(p.overall)}"
                        else -> "App: ${GraderScales.fmt(p.overall)} (likely ${GraderScales.fmt(p.low)}–${GraderScales.fmt(p.high)})"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                val real = r.real
                if (real == null) {
                    Text("Waiting for its real grade", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    val diff = p?.let { it.overall - real.grade }
                    Text(
                        "Real: ${real.company} ${GraderScales.fmt(real.grade)}" +
                            (diff?.let { d -> if (abs(d) < 0.01) " · spot on" else " · app %+.1f".format(d) } ?: ""),
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onEnter) { Text(if (r.real == null) "Enter grade" else "Edit") }
                TextButton(onClick = onRemove) { Text("Remove") }
            }
        }
    }
}

@Composable
private fun RealGradeDialog(vm: MainViewModel, r: ScanRecord, onDone: () -> Unit) {
    var company by remember { mutableStateOf(Grader.fromCode(r.real?.company) ?: Grader.PSA) }
    var grade by remember { mutableStateOf(r.real?.grade?.let(GraderScales::fmt).orEmpty()) }
    var cert by remember { mutableStateOf(r.real?.cert.orEmpty()) }
    val parsed = RawTestSet.parseGrade(grade)
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("Real grade for ${r.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GraderPicker(company, { company = it }, includeOther = true)
                OutlinedTextField(
                    grade, { v -> grade = v.filter { it.isDigit() || it == '.' || it == ',' }.take(4) },
                    label = { Text("Grade (1–10)") }, singleLine = true,
                    isError = grade.isNotBlank() && parsed == null,
                    supportingText = { if (grade.isNotBlank() && parsed == null) Text("Whole or half grades from 1 to 10") },
                )
                OutlinedTextField(
                    cert, { v -> cert = v.filter { it.isLetterOrDigit() || it == '-' }.uppercase().take(20) },
                    label = { Text("Cert number (optional)") }, singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { parsed?.let { vm.setRealGrade(r.id, company.name, it, cert) }; onDone() }, enabled = parsed != null) {
                Text("Save")
            }
        },
        dismissButton = {
            Row {
                if (r.real != null) TextButton(onClick = { vm.clearRealGrade(r.id); onDone() }) { Text("Clear") }
                TextButton(onClick = onDone) { Text("Cancel") }
            }
        },
    )
}
