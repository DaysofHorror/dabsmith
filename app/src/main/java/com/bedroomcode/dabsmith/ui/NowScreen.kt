package com.bedroomcode.dabsmith.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bedroomcode.dabsmith.core.AheadWarning
import com.bedroomcode.dabsmith.core.EnsembleSignal
import com.bedroomcode.dabsmith.core.Level
import com.bedroomcode.dabsmith.data.Heard
import com.bedroomcode.dabsmith.data.TxRepository
import com.bedroomcode.dabsmith.location.AppGraph
import com.bedroomcode.dabsmith.location.DriveService
import com.bedroomcode.dabsmith.location.kmToMilesText
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NowScreen(
    modifier: Modifier,
    hasLocation: Boolean,
    requestLocation: () -> Unit,
    requestNotifications: () -> Unit,
) {
    val ctx = LocalContext.current
    val live by AppGraph.live.collectAsStateWithLifecycle()
    val repoState by AppGraph.repo.state.collectAsStateWithLifecycle()
    val listening by AppGraph.settings.listening.collectAsStateWithLifecycle()
    val driving by DriveService.running.collectAsStateWithLifecycle()
    var filter by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(setOf<String>()) }
    var toast by remember { mutableStateOf<String?>(null) }

    LazyColumn(
        modifier.fillMaxSize().padding(horizontal = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(vertical = 14.dp),
    ) {
        item { Text("Dabsmith", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = Accent) }

        // Data and permission states first.
        when (val s = repoState) {
            is TxRepository.State.Loading, TxRepository.State.Empty -> item {
                StatusCard("Getting Ofcom's DAB transmitter list…") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }
            is TxRepository.State.Error -> item {
                StatusCard(s.message) {
                    Button(onClick = { AppGraph.scope.launch { AppGraph.repo.refresh() } }) { Text("Try again") }
                    Text("Or import the CSV yourself from Settings.", style = MaterialTheme.typography.bodySmall)
                }
            }
            else -> {}
        }
        if (!hasLocation) item {
            StatusCard("Dabsmith needs your location to work out which DAB signals reach you.") {
                Button(onClick = requestLocation) { Text("Allow location") }
            }
        }

        val snap = live.snapshot
        if (snap == null && hasLocation && AppGraph.repo.engine != null) item {
            StatusCard("Waiting for a GPS fix…") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        }

        if (snap != null) {
            // Hero: the signal that matters right now.
            item {
                val st = snap.station(listening)
                val db = if (listening != null) st?.fieldDb else snap.best?.fieldDb
                val level = db?.let { Level.of(it) } ?: Level.NONE
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(listening ?: "Any DAB station", fontSize = 18.sp, color = Color(0xFFB8C1CC))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (listening != null && st == null) "Not on air here" else level.label,
                                fontSize = 44.sp, fontWeight = FontWeight.Black, color = levelColor(level),
                                modifier = Modifier.weight(1f),
                            )
                            SignalBars(level, height = 40)
                        }
                        val best = snap.best
                        val detail = when {
                            st != null -> "on ${st.ensemble} · ~${"%.0f".format(st.fieldDb)} dBµV/m"
                            best != null -> "${best.name} from ${best.bestSite}, ${kmToMilesText(best.bestSiteKm)} away"
                            else -> "No DAB transmitters in range"
                        }
                        Text(detail, color = Color(0xFF8B95A1))
                        Text(
                            "${snap.usableStations} stations on ${snap.usableEnsembles} multiplexes usable here",
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (listening != null) TextButton(onClick = { AppGraph.settings.setListening(null) }) {
                            Text("Stop tracking $listening")
                        }
                    }
                }
            }

            // Warning about the road ahead.
            live.ahead?.let { a ->
                item {
                    val dropping = a.kind == AheadWarning.Kind.DROPPING
                    Card(colors = CardDefaults.cardColors(containerColor = if (dropping) Color(0xFF5A1E1B) else Color(0xFF173D27))) {
                        Text(
                            if (dropping) "⚠ Signal likely to drop in ${kmToMilesText(a.distanceKm)}"
                            else "Signal should return in ${kmToMilesText(a.distanceKm)}",
                            Modifier.padding(16.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        )
                    }
                }
            }
            if (live.aheadProfile.isNotEmpty()) item { AheadStrip(live.aheadProfile) }

            live.nearbyLogs.lastOrNull()?.let { l ->
                item {
                    val date = SimpleDateFormat("d MMM", Locale.UK).format(Date(l.timeMs))
                    Text("You logged “${l.heard.label}” here on $date${l.station?.let { " ($it)" } ?: ""}",
                        color = Color(0xFFF5A623))
                }
            }

            // Big reception log buttons.
            item {
                Text("What can you actually hear?", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heard.entries.forEach { h ->
                        val col = when (h) { Heard.CLEAR -> Level.STRONG; Heard.BREAKING -> Level.PATCHY; Heard.LOST -> Level.NONE }
                        Button(
                            onClick = { toast = if (AppGraph.logNow(h)) "Logged “${h.label}”" else "No GPS fix yet" },
                            modifier = Modifier.weight(1f).height(64.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = levelColor(col), contentColor = Color.Black),
                        ) { Text(h.label, fontWeight = FontWeight.Bold) }
                    }
                }
                toast?.let { Text(it, color = Color(0xFF8B95A1), modifier = Modifier.padding(top = 4.dp)) }
                Text("Only tap when it's safe — or use the buttons on the drive-mode notification.",
                    style = MaterialTheme.typography.bodySmall, color = Color(0xFF6B7480))
            }

            item {
                Button(
                    onClick = {
                        if (driving) DriveService.stop(ctx) else { requestNotifications(); DriveService.start(ctx) }
                    },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (driving) Color(0xFF3A414D) else Accent),
                ) { Text(if (driving) "Stop drive mode" else "Start drive mode (spoken warnings)", fontWeight = FontWeight.Bold) }
            }

            item {
                OutlinedTextField(
                    value = filter, onValueChange = { filter = it },
                    label = { Text("Find a station") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Text("Tap a station to track it. Warnings and the map follow the station you track.",
                    style = MaterialTheme.typography.bodySmall, color = Color(0xFF6B7480))
            }

            val shown = snap.ensembles.filter { e ->
                filter.isBlank() || e.name.contains(filter, true) || e.services.any { it.contains(filter, true) }
            }
            items(shown, key = { it.key }) { e ->
                EnsembleCard(
                    e, open = e.key in expanded || filter.isNotBlank(), listening = listening, filter = filter,
                    onToggle = { expanded = if (e.key in expanded) expanded - e.key else expanded + e.key },
                    onPick = { s -> AppGraph.settings.setListening(if (s == listening) null else s) },
                )
            }
            item {
                Text("Predictions come from Ofcom transmitter data and a terrain-free model, so hills and cuttings can still catch you out. Log what you hear and it will learn.",
                    style = MaterialTheme.typography.bodySmall, color = Color(0xFF6B7480))
            }
        }
    }
}

@Composable
private fun StatusCard(text: String, extra: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
        Column(Modifier.padding(16.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text)
            extra()
        }
    }
}

@Composable
private fun AheadStrip(profile: List<Pair<Double, Double>>) {
    Column {
        Text("Next ${kmToMilesText(profile.last().first)} ahead", color = Color(0xFF8B95A1), fontSize = 13.sp)
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth().height(18.dp).clip(RoundedCornerShape(6.dp))) {
            profile.forEach { (_, db) -> Box(Modifier.weight(1f).fillMaxHeight().background(levelColor(Level.of(db)))) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EnsembleCard(
    e: EnsembleSignal, open: Boolean, listening: String?, filter: String,
    onToggle: () -> Unit, onPick: (String) -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.clickable(onClick = onToggle)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(e.name, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    Text("Block ${e.block} · ${e.bestSite} · ${kmToMilesText(e.bestSiteKm)} · ${e.services.size} stations",
                        color = Color(0xFF8B95A1), fontSize = 13.sp)
                }
                Column(horizontalAlignment = Alignment.End) {
                    SignalBars(e.level)
                    Text(e.level.label, color = levelColor(e.level), fontSize = 13.sp)
                }
            }
            if (open) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                e.services.filter { filter.isBlank() || it.contains(filter, true) || e.name.contains(filter, true) }.forEach { s ->
                    FilterChip(
                        selected = s.equals(listening, true), onClick = { onPick(s) },
                        label = { Text(s) },
                    )
                }
            }
        }
    }
}
