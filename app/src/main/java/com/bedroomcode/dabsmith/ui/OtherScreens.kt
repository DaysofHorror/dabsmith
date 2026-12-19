package com.bedroomcode.dabsmith.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bedroomcode.dabsmith.core.Level
import com.bedroomcode.dabsmith.core.Terrain
import com.bedroomcode.dabsmith.data.DEFAULT_OFCOM_URL
import com.bedroomcode.dabsmith.core.Heard
import com.bedroomcode.dabsmith.data.TxRepository
import com.bedroomcode.dabsmith.location.AppGraph
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun LogScreen(modifier: Modifier) {
    val logs by AppGraph.logs.logs.collectAsStateWithLifecycle()
    val auto by AppGraph.settings.autoCalibrate.collectAsStateWithLifecycle()
    var confirmClear by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("d MMM yyyy, HH:mm", Locale.UK) }
    val learned = remember(logs) { AppGraph.logs.learnedOffset() }

    LazyColumn(
        modifier.fillMaxSize().padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(vertical = 14.dp),
    ) {
        item { Text("Reception log", fontSize = 24.sp, fontWeight = FontWeight.Bold) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${logs.size} reports", fontWeight = FontWeight.SemiBold)
                    Text(
                        when {
                            logs.size < 3 -> "Each report fixes the prediction within about 400 m of that spot. With 8 or more reports Dabsmith also adjusts for your car overall."
                            else -> "From your reports, predictions are adjusted by ${"%+.1f".format(learned)} dB" +
                                if (auto) "." else " (auto-calibration is off in Settings)."
                        },
                        color = Color(0xFF8B95A1),
                    )
                }
            }
        }
        if (logs.isEmpty()) item {
            Text("Nothing logged yet. Use the Clear / Breaking up / Lost buttons on the Now screen or the drive-mode notification.",
                color = Color(0xFF8B95A1))
        }
        items(logs.sortedByDescending { it.timeMs }, key = { it.timeMs }) { l ->
            val col = when (l.heard) { Heard.CLEAR -> Level.STRONG; Heard.BREAKING -> Level.PATCHY; Heard.LOST -> Level.NONE }
            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(l.heard.label, color = levelColor(col), fontWeight = FontWeight.Bold)
                        Text("${l.station ?: "Any DAB"} · ${fmt.format(Date(l.timeMs))}", fontSize = 13.sp)
                        Text("Predicted ${Level.of(l.predictedDb).label.lowercase()} (${"%.0f".format(l.predictedDb)} dBµV/m) · " +
                                "${"%.4f".format(l.lat)}, ${"%.4f".format(l.lon)}",
                            fontSize = 12.sp, color = Color(0xFF8B95A1))
                    }
                    TextButton(onClick = { AppGraph.logs.remove(l) }) { Text("Delete") }
                }
            }
        }
        if (logs.isNotEmpty()) item {
            OutlinedButton(onClick = { confirmClear = true }) { Text("Clear all reports") }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear all reports?") },
        text = { Text("This deletes all ${logs.size} reception reports and resets the learned correction. It can't be undone.") },
        confirmButton = { TextButton(onClick = { AppGraph.logs.clear(); confirmClear = false }) { Text("Clear all") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
    )
}

@Composable
fun SettingsScreen(modifier: Modifier) {
    val s = AppGraph.settings
    val repoState by AppGraph.repo.state.collectAsStateWithLifecycle()
    val terrain by s.terrain.collectAsStateWithLifecycle()
    val manual by s.manualOffset.collectAsStateWithLifecycle()
    val auto by s.autoCalibrate.collectAsStateWithLifecycle()
    val spoken by s.spokenWarnings.collectAsStateWithLifecycle()
    val screenOn by s.keepScreenOn.collectAsStateWithLifecycle()
    val url by s.dataUrl.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val fmt = remember { SimpleDateFormat("d MMM yyyy", Locale.UK) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch { AppGraph.repo.importFrom(uri) }
    }

    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold)

        Section("Transmitter data (Ofcom)") {
            val status = when (val st = repoState) {
                is TxRepository.State.Ready -> "${st.engine.sites.size} transmitter entries, ${st.engine.stationNames.size} stations · updated ${fmt.format(Date(st.updatedMs))}"
                is TxRepository.State.Error -> st.message
                TxRepository.State.Loading -> "Loading…"
                TxRepository.State.Empty -> "Not loaded"
            }
            Text(status, color = Color(0xFF8B95A1))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { scope.launch { AppGraph.repo.refresh() } }) { Text("Update now") }
                OutlinedButton(onClick = { importer.launch(arrayOf("text/*", "application/octet-stream", "*/*")) }) { Text("Import CSV") }
            }
            var editUrl by remember(url) { mutableStateOf(url) }
            OutlinedTextField(editUrl, { editUrl = it }, label = { Text("Download address") }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { s.setDataUrl(editUrl.trim()) }, enabled = editUrl.trim() != url) { Text("Save address") }
                TextButton(onClick = { s.setDataUrl(DEFAULT_OFCOM_URL) }) { Text("Reset") }
            }
            Text("Refreshes itself every 30 days. If Ofcom moves the file, download \"TxParams DAB\" from ofcom.org.uk and import it.",
                fontSize = 12.sp, color = Color(0xFF6B7480))
        }

        Section("Hills (height maps)") {
            val useTerrain by s.useTerrain.collectAsStateWithLifecycle()
            val tilesLeft by AppGraph.terrain.downloading.collectAsStateWithLifecycle()
            val version by AppGraph.terrain.version.collectAsStateWithLifecycle()
            val info = remember(version, tilesLeft) { AppGraph.terrain.cacheInfo() }
            SwitchRow("Account for hills between you and each mast", useTerrain) { s.setUseTerrain(it) }
            Text(
                "${info.first} map tiles saved (${"%.1f".format(info.second / 1_048_576.0)} MB)" +
                    if (tilesLeft > 0) " · downloading $tilesLeft" else "",
                fontSize = 13.sp, color = Color(0xFF8B95A1),
            )
            Text("Free ground-height data from AWS Terrain Tiles. Each new area downloads about 10–20 MB once, then works offline.",
                fontSize = 12.sp, color = Color(0xFF6B7480))
            TextButton(onClick = { AppGraph.terrain.clearCache() }) { Text("Delete saved height maps") }
        }

        Section("Your area") {
            Terrain.entries.forEach { t ->
                Row(Modifier.fillMaxWidth().selectable(terrain == t, onClick = { s.setTerrain(t) }),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(terrain == t, onClick = { s.setTerrain(t) })
                    Text(t.label)
                }
            }
        }

        Section("Calibration") {
            Text("Manual adjustment: ${"%+.0f".format(manual)} dB  (raise it if your car hears more than predicted)")
            Slider(manual.toFloat(), { s.setManualOffset(Math.round(it).toDouble()) }, valueRange = -20f..20f, steps = 39)
            SwitchRow("Learn from my reception log", auto) { s.setAutoCalibrate(it) }
            Text("Learned adjustment: ${"%+.1f".format(AppGraph.logs.learnedOffset())} dB", fontSize = 13.sp, color = Color(0xFF8B95A1))
        }

        Section("Driving") {
            SwitchRow("Spoken dead-zone warnings in drive mode", spoken) { s.setSpokenWarnings(it) }
            SwitchRow("Keep screen on while the app is open", screenOn) { s.setKeepScreenOn(it) }
        }

        Section("How accurate is it?") {
            Text(
                "Dabsmith uses Ofcom's published list of every UK DAB transmitter (location, power, mast height and " +
                    "aerial pattern) and traces the ground between you and each mast using height maps, working out " +
                    "how much each hill blocks the signal (Deygout diffraction). It can't see buildings, trees or cuttings " +
                    "narrower than about 90 m, so treat it as a forecast. Your reception log fixes the spots it gets wrong.",
                color = Color(0xFF8B95A1), fontSize = 13.sp,
            )
            Text("Map © OpenStreetMap contributors. Transmitter data © Ofcom. Terrain: AWS Terrain Tiles (Mapzen).", fontSize = 12.sp, color = Color(0xFF6B7480))
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(14.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.Bold, color = Accent)
            content()
        }
    }
}

@Composable
private fun SwitchRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { onChange(!value) }, verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, onChange)
    }
}
