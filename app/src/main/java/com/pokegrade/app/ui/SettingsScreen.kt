package com.pokegrade.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.pokegrade.app.MainViewModel
import com.pokegrade.app.MagicIndexState
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator

@Composable
fun SettingsScreen(vm: MainViewModel) {
    var anthropic by remember { mutableStateOf(vm.settings.anthropicApiKey) }
    var psaToken by remember { mutableStateOf(vm.settings.psaToken) }
    var auto by remember { mutableStateOf(vm.settings.autoAi) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).padding(top = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        Text("AI second opinion (optional)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Paste an Anthropic API key from console.anthropic.com to let Claude inspect your card photos. " +
                "Each inspection is billed to your Anthropic account (typically a few cents). " +
                "The photo is sent to Anthropic only when you ask for an AI opinion.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            anthropic, { anthropic = it },
            label = { Text("Anthropic API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Run AI inspection automatically after each scan", Modifier.weight(1f))
            Switch(checked = auto, onCheckedChange = { auto = it })
        }

        Text("PSA cert lookups (optional)", style = MaterialTheme.typography.titleMedium)
        Text(
            "Paste a PSA Cert API key (developer.collectors.com) to verify PSA slabs and see population counts. " +
                "Older psacard.com access tokens also work while PSA keeps that service. " +
                "The free tier allows 25 lookups a day; results are cached on the phone.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            psaToken, { psaToken = it },
            label = { Text("PSA API key") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )

        Text("Card recognition from the picture", style = MaterialTheme.typography.titleMedium)
        Text(
            if (vm.hasPokemonIndex) "Pokémon: built in. Cards the text reader can't identify are recognised from their artwork."
            else "Pokémon: this build doesn't include the picture index yet.",
            style = MaterialTheme.typography.bodySmall,
        )
        when (val m = vm.magicIndex) {
            MagicIndexState.NotDownloaded -> {
                Text("Magic: The Gathering: optional download (about 25 MB).", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = vm::downloadMagicIndex) { Text("Download Magic recognition") }
            }
            is MagicIndexState.Downloading -> Row(verticalAlignment = Alignment.CenterVertically) {
                if (m.progress >= 0f) LinearProgressIndicator(progress = { m.progress }, modifier = Modifier.weight(1f))
                else LinearProgressIndicator(modifier = Modifier.weight(1f))
                Spacer(Modifier.width(10.dp))
                Text(if (m.progress >= 0f) "${(m.progress * 100).toInt()}%" else "Downloading…", style = MaterialTheme.typography.bodySmall)
            }
            is MagicIndexState.Ready -> {
                Text("Magic: The Gathering: downloaded (${"%,d".format(m.cards)} artworks, built ${m.built}).", style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton(onClick = vm::downloadMagicIndex) { Text("Update") }
                    TextButton(onClick = vm::deleteMagicIndex) { Text("Remove") }
                }
            }
            is MagicIndexState.Failed -> {
                Text(m.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = vm::downloadMagicIndex) { Text("Try again") }
            }
        }

        Text("Reference back", style = MaterialTheme.typography.titleMedium)
        val hasRef = remember(vm.referenceVersion) { vm.settings.referenceBack != null }
        Text(
            if (hasRef) "Saved. Backs you scan are compared with your known-genuine card."
            else "None saved. Scan the back of a card you know is real and tap \"Save as my genuine reference\".",
            style = MaterialTheme.typography.bodySmall,
        )
        if (hasRef) OutlinedButton(onClick = vm::clearReference) { Text("Clear reference back") }

        Text("Shared dataset", style = MaterialTheme.typography.titleMedium)
        if (!vm.dataset.available) {
            Text("Not set up in this build of the app.", style = MaterialTheme.typography.bodySmall)
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Upload labelled scans to help improve grading and fake detection", Modifier.weight(1f))
                Switch(checked = vm.shareScans, onCheckedChange = vm::updateShareScans)
            }
            vm.anonymousId?.let { Text("Your anonymous ID: $it", style = MaterialTheme.typography.bodySmall) }
            OutlinedButton(onClick = vm::deleteMyScans) { Text("Delete my uploaded scans") }
            vm.settingsMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }

        var showPolicy by remember { mutableStateOf(false) }
        TextButton(onClick = { showPolicy = !showPolicy }) { Text(if (showPolicy) "Hide privacy policy" else "Privacy policy") }
        if (showPolicy) Text(rememberPolicyText(), style = MaterialTheme.typography.bodySmall)

        Text(
            "Card data and prices come from the free TCGdex database (TCGplayer and Cardmarket prices, updated daily).",
            style = MaterialTheme.typography.bodySmall,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = vm::back) { Text("Cancel") }
            Button(onClick = { vm.saveSettings(anthropic, auto, psaToken) }) { Text("Save") }
        }
    }
}
