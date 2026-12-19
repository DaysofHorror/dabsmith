package com.bedroomcode.dabsmith.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import com.bedroomcode.dabsmith.core.*
import com.bedroomcode.dabsmith.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Live result shared by the screens and the drive-mode service. */
data class LiveState(
    val location: Location? = null,
    val snapshot: Snapshot? = null,
    val params: ModelParams = ModelParams(),
    val headingDeg: Double? = null,
    val speedMps: Double = 0.0,
    val ahead: AheadWarning? = null,
    val aheadProfile: List<Pair<Double, Double>> = emptyList(),
    val nearbyLogs: List<ReceptionLog> = emptyList(),
)

const val KM_PER_MILE = 1.609344
fun kmToMilesText(km: Double): String {
    val mi = km / KM_PER_MILE
    return if (mi < 1) "${"%.1f".format(mi)} miles" else "${"%.0f".format(mi)} mile${if (mi >= 1.5) "s" else ""}"
}

/** Single place that wires the app together (no DI library needed). */
@OptIn(ExperimentalCoroutinesApi::class)
object AppGraph {
    lateinit var settings: Settings; private set
    lateinit var repo: TxRepository; private set
    lateinit var logs: LogStore; private set
    lateinit var location: LocationHub; private set
    lateinit var terrain: TerrainTiles; private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var ready = false

    lateinit var params: StateFlow<ModelParams>; private set
    lateinit var live: StateFlow<LiveState>; private set

    @Synchronized
    fun init(ctx: Context) {
        if (ready) return
        val app = ctx.applicationContext
        settings = Settings(app)
        repo = TxRepository(app, settings)
        logs = LogStore(app)
        location = LocationHub(app)
        terrain = TerrainTiles(app, scope)

        val groundM = location.fix.map { loc ->
            if (loc != null && loc.hasAltitude()) {
                // GPS height is above the ellipsoid; UK sea level sits ~50 m above it. Round to calm updates.
                (((loc.altitude - 50) / 25).toInt() * 25).toDouble().coerceAtLeast(0.0)
            } else 100.0
        }.distinctUntilChanged()

        val base = combine(settings.terrain, settings.manualOffset, settings.autoCalibrate, logs.logs, groundM) {
                t, manual, auto, all, g ->
            ModelParams(
                terrain = t, offsetDb = manual + if (auto) logs.learnedOffset() else 0.0, groundM = g,
                logs = all.map { it.toPoint() },
            )
        }
        params = combine(base, settings.useTerrain, terrain.version) { b, use, v ->
            b.copy(dem = if (use) terrain else null, demVersion = v)
        }.stateIn(scope, SharingStarted.Eagerly, ModelParams())

        var lastHeading: Double? = null
        var lastLoc: Location? = null
        val steadyFix = location.fix.distinctUntilChanged { a, b ->
            a != null && b != null && a.distanceTo(b) < 40f && b.time - a.time < 5_000
        }
        live = combine(repo.state, steadyFix, params, settings.listening, logs.logs) { s, loc, p, station, allLogs ->
            Inputs(s, loc, p, station, allLogs)
        }.mapLatest { i ->
            val engine = when (val s = i.state) {
                is TxRepository.State.Ready -> s.engine
                is TxRepository.State.Error -> s.engine
                else -> null
            }
            val loc = i.loc
            if (engine == null || loc == null) return@mapLatest LiveState(location = loc, params = i.p)
            val snap = engine.evaluate(loc.latitude, loc.longitude, i.p)

            // Heading: GPS course when moving, otherwise from the last two fixes.
            val prev = lastLoc
            val heading = when {
                loc.hasBearing() && loc.speed > 2f -> loc.bearing.toDouble()
                prev != null && prev.distanceTo(loc) > 30 -> prev.bearingTo(loc).toDouble().let { (it + 360) % 360 }
                else -> lastHeading
            }
            if (prev == null || prev.distanceTo(loc) > 30) lastLoc = loc
            lastHeading = heading
            val speed = if (loc.hasSpeed()) loc.speed.toDouble() else 0.0

            var profile = emptyList<Pair<Double, Double>>()
            var ahead: AheadWarning? = null
            if (heading != null && speed > 3.0) {
                val r = LookAhead.check(engine, loc.latitude, loc.longitude, heading, speed, i.station, i.p)
                profile = r.first; ahead = r.second
            }
            val near = i.logs.filter { Geo.distanceKm(it.lat, it.lon, loc.latitude, loc.longitude) < 0.3 }
            LiveState(loc, snap, i.p, heading, speed, ahead, profile, near)
        }.flowOn(Dispatchers.Default).stateIn(scope, SharingStarted.Eagerly, LiveState())

        ready = true
        scope.launch { repo.init() }
    }

    private data class Inputs(
        val state: TxRepository.State, val loc: Location?, val p: ModelParams,
        val station: String?, val logs: List<ReceptionLog>,
    )

    /** Record what the user actually heard right now. Returns false if there's no fix yet. */
    fun logNow(heard: Heard): Boolean {
        val loc = location.fix.value ?: return false
        val engine = repo.engine ?: return false
        val station = settings.listening.value
        val raw = engine.targetAt(loc.latitude, loc.longitude, station, params.value.copy(offsetDb = 0.0, logs = emptyList()))
        logs.add(ReceptionLog(System.currentTimeMillis(), loc.latitude, loc.longitude, station, heard, raw))
        return true
    }
}

/** Shares one GPS subscription between the app screen and the drive-mode service. */
class LocationHub(private val ctx: Context) {
    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val _fix = MutableStateFlow<Location?>(null)
    val fix: StateFlow<Location?> = _fix
    private var users = 0

    // Full object (not a lambda) so older Android versions don't crash on the other callbacks.
    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val cur = _fix.value
            // Prefer GPS; accept network fixes only if we have nothing better recently.
            if (cur == null || loc.provider == LocationManager.GPS_PROVIDER ||
                loc.time - cur.time > 20_000 || loc.accuracy <= cur.accuracy
            ) _fix.value = loc
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun acquire() {
        users++
        if (users > 1) return
        try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { if (_fix.value == null) _fix.value = it }
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 5f, listener, Looper.getMainLooper())
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 25f, listener, Looper.getMainLooper())
        } catch (_: SecurityException) {
            users--
        }
    }

    @Synchronized
    fun release() {
        if (users == 0) return
        users--
        if (users == 0) lm.removeUpdates(listener)
    }

    /** Call after the permission is granted so a waiting screen can start. */
    @Synchronized
    fun restart() {
        if (users > 0) { lm.removeUpdates(listener); val u = users; users = 0; repeat(u) { acquire() } }
    }
}
