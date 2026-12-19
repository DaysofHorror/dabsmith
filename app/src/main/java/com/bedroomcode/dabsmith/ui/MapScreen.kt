package com.bedroomcode.dabsmith.ui

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.bedroomcode.dabsmith.core.Level
import com.bedroomcode.dabsmith.core.Heard
import com.bedroomcode.dabsmith.location.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.osmdroid.events.DelayedMapListener
import org.osmdroid.events.MapListener
import org.osmdroid.events.ScrollEvent
import org.osmdroid.events.ZoomEvent
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.GroundOverlay
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Overlay

@Composable
fun MapScreen(modifier: Modifier) {
    val live by AppGraph.live.collectAsStateWithLifecycle()
    val listening by AppGraph.settings.listening.collectAsStateWithLifecycle()
    val params by AppGraph.params.collectAsStateWithLifecycle()
    val repoState by AppGraph.repo.state.collectAsStateWithLifecycle()
    val logs by AppGraph.logs.logs.collectAsStateWithLifecycle()
    var onlyStation by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var followMe by remember { mutableStateOf(true) }
    val tilesLeft by AppGraph.terrain.downloading.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val lifecycle = (ctx as androidx.activity.ComponentActivity).lifecycle

    val target = if (onlyStation) listening else null
    val targetNow = rememberUpdatedState(target)

    // Holders for overlays we replace as things change.
    val heat = remember { arrayOfNulls<GroundOverlay>(1) }
    val dynamic = remember { mutableListOf<Overlay>() }
    val me = remember { arrayOfNulls<Marker>(1) }
    var job by remember { mutableStateOf<Job?>(null) }
    val mapView = remember {
        MapView(ctx).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            controller.setZoom(11.0)
            val loc = AppGraph.location.fix.value
            controller.setCenter(if (loc != null) GeoPoint(loc.latitude, loc.longitude) else GeoPoint(53.70, -2.32))
        }
    }
    val mapRef: MapView? = mapView

    fun redraw(map: MapView) {
        val engine = AppGraph.repo.engine ?: return
        val bb = map.boundingBox
        if (map.width == 0 || map.height == 0) return
        job?.cancel()
        job = scope.launch {
            busy = true
            try {
                val cols = 48
                val rows = (cols * map.height / map.width.toFloat()).toInt().coerceIn(20, 120)
                val p = AppGraph.params.value
                val t = targetNow.value
                val bmp = withContext(Dispatchers.Default) {
                    val g = engine.grid(bb.latNorth, bb.latSouth, bb.lonWest, bb.lonEast, cols, rows, t, p)
                    val px = IntArray(g.size) { levelArgb(Level.of(g[it]), 150) }
                    Bitmap.createBitmap(px, cols, rows, Bitmap.Config.ARGB_8888)
                }
                heat[0]?.let { map.overlays.remove(it) }
                val ov = GroundOverlay().apply {
                    image = bmp
                    setPosition(GeoPoint(bb.latNorth, bb.lonWest), GeoPoint(bb.latSouth, bb.lonEast))
                }
                map.overlays.add(0, ov)
                heat[0] = ov

                // Transmitters in view carrying the target (or everything), plus logged reception.
                dynamic.forEach { map.overlays.remove(it) }
                dynamic.clear()
                val sites = engine.sites.filter {
                    it.lat in bb.latSouth..bb.latNorth && it.lon in bb.lonWest..bb.lonEast &&
                        (t == null || it.services.any { s -> s.equals(t, true) })
                }.distinctBy { it.siteName }.take(80)
                sites.forEach { s ->
                    dynamic += Marker(map).apply {
                        position = GeoPoint(s.lat, s.lon)
                        icon = dot(0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 26)
                        setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        title = s.siteName
                        snippet = engine.sites.filter { it.siteName == s.siteName }.joinToString("\n") {
                            "${it.ensembleName} (${it.block}) · ${"%.0f".format(it.erpW)} W"
                        }
                    }
                }
                AppGraph.logs.logs.value.filter { it.lat in bb.latSouth..bb.latNorth && it.lon in bb.lonWest..bb.lonEast }
                    .forEach { l ->
                        val col = when (l.heard) { Heard.CLEAR -> Level.STRONG; Heard.BREAKING -> Level.PATCHY; Heard.LOST -> Level.NONE }
                        dynamic += Marker(map).apply {
                            position = GeoPoint(l.lat, l.lon)
                            icon = dot(levelArgb(col, 255), 0xFF000000.toInt(), 34)
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                            title = "You logged: ${l.heard.label}"
                            snippet = l.station ?: "Any DAB"
                        }
                    }
                map.overlays.addAll(1, dynamic)
                map.invalidate()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("Dabsmith", "Map redraw failed", e)
            } finally {
                busy = false
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        AndroidView(modifier = Modifier.fillMaxSize(), factory = { mapView })

        // Hook the map up once; pause/resume tiles with the screen and only shut it down when leaving the tab.
        DisposableEffect(Unit) {
            val listener = DelayedMapListener(object : MapListener {
                override fun onScroll(event: ScrollEvent?): Boolean { redraw(mapView); return false }
                override fun onZoom(event: ZoomEvent?): Boolean { redraw(mapView); return false }
            }, 500)
            mapView.addMapListener(listener)
            mapView.setOnTouchListener { _, _ -> followMe = false; false }
            val obs = LifecycleEventObserver { _, e ->
                when (e) {
                    Lifecycle.Event.ON_RESUME -> mapView.onResume()
                    Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                    else -> {}
                }
            }
            lifecycle.addObserver(obs)
            mapView.onResume()
            mapView.post { redraw(mapView) }
            onDispose {
                lifecycle.removeObserver(obs)
                mapView.removeMapListener(listener)
                job?.cancel()
                mapView.onPause()
                mapView.onDetach()
            }
        }

        // Redraw when the target, model, data or logs change.
        LaunchedEffect(target, params, repoState, logs) { mapRef?.let { redraw(it) } }

        // Keep the "me" marker (and the view, while following) on the current fix.
        LaunchedEffect(live.location) {
            val map = mapRef ?: return@LaunchedEffect
            val loc = live.location ?: return@LaunchedEffect
            try {
                val p = GeoPoint(loc.latitude, loc.longitude)
                val m = me[0] ?: Marker(map).also {
                    it.icon = dot(0xFF4FC3F7.toInt(), 0xFFFFFFFF.toInt(), 44)
                    it.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    it.title = "You"
                    map.overlays.add(it); me[0] = it
                }
                m.position = p
                if (followMe) map.controller.animateTo(p)
                map.invalidate()
            } catch (e: Exception) {
                android.util.Log.e("Dabsmith", "Location marker failed", e)
            }
        }

        // Top controls.
        Column(Modifier.align(Alignment.TopCenter).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = onlyStation && listening != null, enabled = listening != null,
                    onClick = { onlyStation = true }, label = { Text(listening ?: "Track a station first") },
                    colors = FilterChipDefaults.filterChipColors(containerColor = Panel),
                )
                FilterChip(
                    selected = !onlyStation || listening == null,
                    onClick = { onlyStation = false }, label = { Text("Any DAB") },
                    colors = FilterChipDefaults.filterChipColors(containerColor = Panel),
                )
            }
            if (busy) LinearProgressIndicator(Modifier.width(160.dp).padding(top = 4.dp))
            if (tilesLeft > 0) Text(
                "Downloading height maps… $tilesLeft left",
                Modifier.padding(top = 4.dp).clip(RoundedCornerShape(8.dp)).background(Panel).padding(horizontal = 8.dp, vertical = 4.dp),
                fontSize = 12.sp, color = Color(0xFFF5A623),
            )
        }

        // Legend + recentre.
        Row(
            Modifier.align(Alignment.BottomCenter).padding(10.dp).clip(RoundedCornerShape(10.dp))
                .background(Panel.copy(alpha = 0.92f)).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Level.entries.forEach { l ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(12.dp).clip(RoundedCornerShape(3.dp)).background(levelColor(l)))
                    Spacer(Modifier.width(4.dp))
                    Text(l.label, fontSize = 12.sp)
                }
            }
            if (!followMe) TextButton(onClick = {
                followMe = true
                val loc = AppGraph.location.fix.value
                if (loc != null) mapRef?.controller?.animateTo(GeoPoint(loc.latitude, loc.longitude))
            }) { Text("Me") }
        }
        if (repoState !is com.bedroomcode.dabsmith.data.TxRepository.State.Ready && AppGraph.repo.engine == null) {
            Text("Transmitter data not loaded yet", Modifier.align(Alignment.Center).background(Panel).padding(12.dp), color = Color.White)
        }
    }
}

private fun dot(fill: Int, stroke: Int, sizePx: Int) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(fill)
    setStroke(4, stroke)
    setSize(sizePx, sizePx)
}
