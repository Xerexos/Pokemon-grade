package com.pokegrade.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.pokegrade.app.MainViewModel
import com.pokegrade.app.data.ScanRecord
import com.pokegrade.core.pricing.PriceEstimator
import java.text.DateFormat
import java.util.Date

@Composable
fun CollectionScreen(vm: MainViewModel) {
    var tab by remember { mutableStateOf(0) }
    var binder by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<ScanRecord?>(null) }

    Column(Modifier.fillMaxSize().padding(top = 28.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("My cards", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = vm::openTestSet) { Text("Test set (${vm.testSet.size})") }
        }
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Collection (${vm.collection.sumOf { it.quantity }})") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Recent scans (${vm.scans.size})") })
        }

        if (tab == 0) {
            Summary(vm)
            if (vm.binders.size > 1) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(selected = binder == null, onClick = { binder = null }, label = { Text("All") })
                    vm.binders.forEach { b -> FilterChip(selected = binder == b, onClick = { binder = b }, label = { Text(b) }) }
                }
            }
            val items = vm.collection.filter { binder == null || it.binder == binder }
            if (items.isEmpty()) {
                Empty("No cards in your collection yet. Scan a card and tap \"Add to collection\".")
            } else {
                CardList(vm, items, showQuantity = true) { editing = it }
            }
        } else {
            if (vm.scans.isEmpty()) Empty("Cards you scan appear here.")
            else CardList(vm, vm.scans, showQuantity = false) { editing = it }
        }
    }

    editing?.let { r -> EditDialog(vm, r) { editing = null } }
}

@Composable
private fun Summary(vm: MainViewModel) {
    Card(Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("Collection value", style = MaterialTheme.typography.labelMedium)
            Text("$" + PriceEstimator.fmt(vm.collectionValue), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            val h = vm.valueHistory
            if (h.size >= 2) {
                val change = h.last().totalUsd - h[h.size - 2].totalUsd
                Text(
                    (if (change >= 0) "+" else "−") + "$" + PriceEstimator.fmt(kotlin.math.abs(change)) +
                        " since " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(h[h.size - 2].at)),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                // Collection value over time: one point per price refresh.
                ValueChart(
                    points = h.map { ChartPoint(it.at / 86_400_000.0, it.totalUsd) },
                    endX = h.last().at / 86_400_000.0,
                    currency = "$",
                    step = false,
                    height = 120,
                )
            }
            val unpriced = vm.collection.count { it.valueUsd == null }
            if (unpriced > 0) {
                Text("$unpriced card(s) have no database price and aren't counted.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = vm::refreshPrices, enabled = vm.refreshing == null && vm.collection.isNotEmpty()) {
                    Icon(Icons.Default.Refresh, null); Spacer(Modifier.width(6.dp)); Text("Refresh prices")
                }
                vm.refreshing?.let { Text("  $it", style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun CardList(vm: MainViewModel, items: List<ScanRecord>, showQuantity: Boolean, onClick: (ScanRecord) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        items(items, key = { it.id }) { r ->
            Row(
                Modifier.fillMaxWidth().clickable { onClick(r) }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(
                    vm.thumbnail(r), r.name,
                    Modifier.width(54.dp).height(75.dp).clip(RoundedCornerShape(4.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(r.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    r.englishName?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                    Text(
                        listOfNotNull(r.setName, r.number?.let { "#$it" }).joinToString(" · ").ifEmpty { "Not identified" },
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        listOfNotNull(r.gradeText, if (r.inCollection && !showQuantity) "In ${r.binder}" else null,
                            DateFormat.getDateInstance(DateFormat.SHORT).format(Date(r.createdAt))).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(r.valueUsd?.let { "$" + PriceEstimator.fmt(it) } ?: "—", fontWeight = FontWeight.Bold)
                    if (showQuantity && r.quantity > 1) Text("× ${r.quantity}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun EditDialog(vm: MainViewModel, r: ScanRecord, onDone: () -> Unit) {
    var binder by remember { mutableStateOf(r.binder) }
    var qty by remember { mutableStateOf(r.quantity) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(r.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                r.englishName?.let { Text(it) }
                Text(listOfNotNull(r.setName, r.number?.let { "#$it" }, r.rarity).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                r.gradeText?.let { Text("Grade: $it", style = MaterialTheme.typography.bodySmall) }
                r.slabCert?.let { Text("Cert #$it", style = MaterialTheme.typography.bodySmall) }
                r.verdict?.let { Text("Real or fake: $it", style = MaterialTheme.typography.bodySmall) }
                Text(
                    "Value: " + (r.valueUsd?.let { "$" + PriceEstimator.fmt(it) } ?: "no database price") +
                        (r.priceUpdatedAt?.let { " (" + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) + ")" } ?: ""),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(binder, { binder = it.take(40) }, label = { Text("Binder") }, singleLine = true)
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
            }
        },
        confirmButton = {
            Button(onClick = { vm.updateCollectionItem(r.id, binder, qty); onDone() }) {
                Text(if (r.inCollection) "Save" else "Add to collection")
            }
        },
        dismissButton = {
            Row {
                if (r.inCollection) TextButton(onClick = { vm.removeFromCollection(r.id); onDone() }) { Text("Remove") }
                TextButton(onClick = { vm.deleteScan(r.id); onDone() }) { Text("Delete scan") }
            }
        },
    )
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
