package com.bedroomcode.dabsmith.core

import kotlin.math.*

enum class Terrain(val label: String, val clutterDb: Double) {
    OPEN("Open countryside / motorways", 12.0),
    MIXED("Mixed (default)", 18.0),
    HILLY("Built-up or wooded", 24.0),
}

enum class Level(val label: String) {
    STRONG("Strong"), GOOD("Good"), PATCHY("Patchy"), NONE("No signal");

    companion object {
        // Field strength (dBµV/m) at a car aerial. Ofcom plans mobile DAB around 58 dBµV/m.
        const val STRONG_DB = 58.0
        const val GOOD_DB = 50.0
        const val PATCHY_DB = 42.0
        fun of(db: Double) = when {
            db >= STRONG_DB -> STRONG
            db >= GOOD_DB -> GOOD
            db >= PATCHY_DB -> PATCHY
            else -> NONE
        }
    }
}

data class ModelParams(
    val terrain: Terrain = Terrain.MIXED,
    /** Added to every prediction: personal calibration (manual + learned from logs). */
    val offsetDb: Double = 0.0,
    /** Ground height of the listener (used only when height maps aren't available). */
    val groundM: Double = 100.0,
    /** Height maps; null = distance-only model. */
    val dem: TerrainProvider? = null,
    /** Bumped when more height maps arrive, so results recompute. */
    val demVersion: Int = 0,
    /** The user's reception reports, for local learning. */
    val logs: List<LogPoint> = emptyList(),
)

object Propagation {
    /** Use real terrain for masts up to this far away; beyond it the signal is weak anyway. */
    const val TERRAIN_RANGE_KM = 120.0

    fun erpDbW(tx: TxSite, bearingFromTx: Double) = 10 * log10(tx.erpW) - patternLoss(tx, bearingFromTx)

    /** Distance-only estimate (Okumura-Hata, capped at free space). No offset applied. */
    fun hata(tx: TxSite, dKm: Double, bearingFromTx: Double, p: ModelParams): Double {
        val f = tx.freqMHz
        val logF = log10(f)
        val hb = (tx.aeHeightM + 0.5 * max(0.0, tx.siteHeightM - p.groundM)).coerceIn(20.0, 400.0)
        val logHb = log10(hb)
        val hm = 1.5
        val aHm = (1.1 * logF - 0.7) * hm - (1.56 * logF - 0.8)
        val logD = log10(max(dKm, 0.2))
        val urban = 69.55 + 26.16 * logF - 13.82 * logHb - aHm + (44.9 - 6.55 * logHb) * logD
        val suburban = urban - 2 * log10(f / 28).pow(2) - 5.4
        val open = urban - 4.78 * logF.pow(2) + 18.33 * logF - 40.94
        val loss = when (p.terrain) {
            Terrain.HILLY -> urban
            Terrain.MIXED -> suburban
            // Pure Hata "open" is far too optimistic for UK roads, so use halfway.
            Terrain.OPEN -> (suburban + open) / 2
        }
        val erp = erpDbW(tx, bearingFromTx)
        val hataE = erp + 32.15 - loss + 20 * logF + 77.2
        val freeSpace = 106.9 + (erp - 30) - 20 * logD
        return min(hataE, freeSpace)
    }

    /**
     * Terrain estimate before hills: free space minus local clutter (cars, trees, buildings).
     * The ground itself, including the earth's curve, is handled by the diffraction loss.
     */
    @Suppress("UNUSED_PARAMETER")
    fun terrainBase(tx: TxSite, dKm: Double, bearingFromTx: Double, txAboveRxM: Double, p: ModelParams): Double {
        val erp = erpDbW(tx, bearingFromTx)
        val freeSpace = 106.9 + (erp - 30) - 20 * log10(max(dKm, 0.2))
        return freeSpace - p.terrain.clutterDb
    }

    /** Best estimate for one mast at one point (no offset). */
    fun field(tx: TxSite, lat: Double, lon: Double, p: ModelParams, stepKm: Double = 0.15): Double {
        val d = max(Geo.distanceKm(tx.lat, tx.lon, lat, lon), 0.2)
        val b = Geo.bearingDeg(tx.lat, tx.lon, lat, lon)
        val dem = p.dem
        if (dem != null && d <= TERRAIN_RANGE_KM) {
            val path = TerrainPath.path(dem, tx.lat, tx.lon, tx.siteHeightM, tx.aeHeightM, lat, lon, tx.freqMHz, stepKm)
            if (path != null) return terrainBase(tx, d, b, path.txAboveRxM, p) - path.diffractionDb
        }
        return hata(tx, d, b, p)
    }

    private fun patternLoss(tx: TxSite, bearing: Double): Double {
        val pat = tx.patternDb ?: return 0.0
        val pos = ((bearing % 360) + 360) % 360 / 10.0
        val i = floor(pos).toInt() % 36
        val j = (i + 1) % 36
        val t = pos - floor(pos)
        return pat[i] * (1 - t) + pat[j] * t
    }
}

data class EnsembleSignal(
    val key: String,
    val name: String,
    val block: String,
    val fieldDb: Double,
    val bestSite: String,
    val bestSiteKm: Double,
    val services: List<String>,
) { val level get() = Level.of(fieldDb) }

data class StationSignal(val name: String, val fieldDb: Double, val ensemble: String) {
    val level get() = Level.of(fieldDb)
}

data class Snapshot(
    val lat: Double,
    val lon: Double,
    val ensembles: List<EnsembleSignal>,
    val stations: List<StationSignal>,
    /** True when real terrain was used for every nearby mast. */
    val terrainUsed: Boolean = false,
) {
    val usableEnsembles get() = ensembles.count { it.level <= Level.GOOD }
    val usableStations get() = stations.count { it.level <= Level.GOOD }
    val best get() = ensembles.firstOrNull()

    fun station(name: String?): StationSignal? =
        if (name == null) null else stations.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /** The signal we care about: the chosen station, or the strongest multiplex. */
    fun targetDb(station: String?): Double =
        station(station)?.fieldDb ?: if (station != null) -99.0 else (best?.fieldDb ?: -99.0)
}

/** Everything needed to work out DAB coverage at any point, built once from the Ofcom file. */
class CoverageEngine(val sites: List<TxSite>) {
    private val maxRangeKm = 180.0
    val stationNames: List<String> = sites.flatMap { it.services }.distinct().sortedBy { it.lowercase() }

    /** Index of the physical mast for each entry, so terrain paths are shared between multiplexes. */
    private val mastIndex: IntArray = run {
        val ids = HashMap<String, Int>()
        IntArray(sites.size) { i ->
            val s = sites[i]
            ids.getOrPut("%.4f,%.4f".format(s.lat, s.lon)) { ids.size }
        }
    }

    private fun nearbyIdx(lat: Double, lon: Double, extraKm: Double = 0.0): List<Int> {
        val r = maxRangeKm + extraKm
        val dLat = r / 111.0
        val dLon = r / (111.0 * cos(Math.toRadians(lat)))
        return sites.indices.filter { abs(sites[it].lat - lat) < dLat && abs(sites[it].lon - lon) < dLon }
    }

    fun evaluate(lat: Double, lon: Double, p: ModelParams, stepKm: Double = 0.15): Snapshot {
        val groups = HashMap<String, MutableList<Pair<TxSite, Double>>>()
        val diffByMast = HashMap<Int, TerrainPath.Path?>()
        var allTerrain = p.dem != null
        val dem = p.dem
        for (i in nearbyIdx(lat, lon)) {
            val tx = sites[i]
            val d = Geo.distanceKm(tx.lat, tx.lon, lat, lon)
            if (d > maxRangeKm) continue
            val dd = max(d, 0.2)
            val b = Geo.bearingDeg(tx.lat, tx.lon, lat, lon)
            val e = if (dem != null && d <= Propagation.TERRAIN_RANGE_KM) {
                val path = diffByMast.getOrPut(mastIndex[i]) {
                    TerrainPath.path(dem, tx.lat, tx.lon, tx.siteHeightM, tx.aeHeightM, lat, lon, tx.freqMHz, stepKm)
                }
                if (path != null) Propagation.terrainBase(tx, dd, b, path.txAboveRxM, p) - path.diffractionDb
                else { allTerrain = false; Propagation.hata(tx, dd, b, p) }
            } else Propagation.hata(tx, dd, b, p)
            groups.getOrPut(tx.ensembleKey) { ArrayList() }.add(tx to e + p.offsetDb)
        }
        val ensembles = groups.values.map { list ->
            // Sites in one ensemble share a frequency (single-frequency network), so their power adds.
            val total = 10 * log10(list.sumOf { 10.0.pow(it.second / 10) })
            val (bestTx, _) = list.maxBy { it.second }
            val services = list.flatMap { it.first.services }.distinct()
            val logs = p.logs.filter { l -> l.station == null || services.any { it.equals(l.station, true) } }
            EnsembleSignal(
                key = bestTx.ensembleKey,
                name = bestTx.ensembleName,
                block = bestTx.block,
                fieldDb = LocalLearning.adjust(total, lat, lon, logs),
                bestSite = bestTx.siteName,
                bestSiteKm = Geo.distanceKm(bestTx.lat, bestTx.lon, lat, lon),
                services = services,
            )
        }.sortedByDescending { it.fieldDb }

        val stations = HashMap<String, StationSignal>()
        for (e in ensembles) for (s in e.services) {
            val k = s.lowercase()
            val cur = stations[k]
            if (cur == null || e.fieldDb > cur.fieldDb) stations[k] = StationSignal(s, e.fieldDb, e.name)
        }
        return Snapshot(lat, lon, ensembles, stations.values.sortedByDescending { it.fieldDb }, allTerrain)
    }

    /**
     * Grid for the map: best single-mast signal per cell for one station (or any multiplex if null).
     * Uses terrain where available, skipping masts that can't beat the best found so far.
     * Returns rows*cols values in dBµV/m, row 0 = north.
     */
    fun grid(
        north: Double, south: Double, west: Double, east: Double,
        cols: Int, rows: Int, station: String?, p: ModelParams,
    ): DoubleArray {
        val cLat = (north + south) / 2
        val cLon = (west + east) / 2
        val spanKm = Geo.distanceKm(north, west, south, east) / 2
        var cand = nearbyIdx(cLat, cLon, spanKm)
        if (station != null) cand = cand.filter { i -> sites[i].services.any { it.equals(station, true) } }
        val candArr = cand.toIntArray()
        val margin = LocalLearning.RADIUS_KM / 100.0
        val logs = LocalLearning.relevant(p.logs, station, station == null).filter {
            it.lat in (south - margin)..(north + margin) && it.lon in (west - margin * 2)..(east + margin * 2)
        }
        // Coarser terrain sampling when zoomed out, to keep the map quick.
        val step = (spanKm / 60).coerceIn(0.3, 1.5)
        val dem = p.dem
        val out = DoubleArray(rows * cols) { -99.0 }

        java.util.stream.IntStream.range(0, rows).parallel().forEach { r ->
            val lat = north - (north - south) * (r + 0.5) / rows
            val bounds = DoubleArray(candArr.size)
            val dist = DoubleArray(candArr.size)
            val bear = DoubleArray(candArr.size)
            val order = arrayOfNulls<Int>(candArr.size)
            val pathCache = HashMap<Int, TerrainPath.Path?>()
            for (c in 0 until cols) {
                val lon = west + (east - west) * (c + 0.5) / cols
                val rxGround = dem?.elevation(lat, lon)?.toDouble()
                for (k in candArr.indices) {
                    val tx = sites[candArr[k]]
                    val d = max(Geo.distanceKm(tx.lat, tx.lon, lat, lon), 0.2)
                    dist[k] = d
                    bear[k] = Geo.bearingDeg(tx.lat, tx.lon, lat, lon)
                    bounds[k] = when {
                        d > maxRangeKm -> -999.0
                        dem != null && d <= Propagation.TERRAIN_RANGE_KM && rxGround != null && !rxGround.isNaN() ->
                            Propagation.terrainBase(tx, d, bear[k], tx.siteHeightM + tx.aeHeightM - rxGround, p)
                        else -> Propagation.hata(tx, d, bear[k], p)
                    }
                    order[k] = k
                }
                order.sortByDescending { bounds[it!!] }
                pathCache.clear()
                var best = -99.0
                for (o in order) {
                    val k = o!!
                    if (bounds[k] <= best || bounds[k] < -500) break
                    val i = candArr[k]
                    val tx = sites[i]
                    val d = dist[k]
                    val e = if (dem != null && d <= Propagation.TERRAIN_RANGE_KM) {
                        val path = pathCache.getOrPut(mastIndex[i]) {
                            TerrainPath.path(dem, tx.lat, tx.lon, tx.siteHeightM, tx.aeHeightM, lat, lon, tx.freqMHz, step)
                        }
                        if (path != null) bounds[k] - path.diffractionDb else Propagation.hata(tx, d, bear[k], p)
                    } else bounds[k]
                    if (e > best) best = e
                }
                out[r * cols + c] = LocalLearning.adjust(best + p.offsetDb, lat, lon, logs)
            }
        }
        return out
    }

    /** Signal for one target at a single point (used for look-ahead). */
    fun targetAt(lat: Double, lon: Double, station: String?, p: ModelParams, stepKm: Double = 0.15): Double =
        evaluate(lat, lon, p, stepKm).targetDb(station)
}

data class AheadWarning(val kind: Kind, val distanceKm: Double) {
    enum class Kind { DROPPING, RECOVERING }
}

/** Looks along the current heading for a coming dead zone (or the end of one). */
object LookAhead {
    fun check(
        engine: CoverageEngine, lat: Double, lon: Double, headingDeg: Double, speedMps: Double,
        station: String?, p: ModelParams,
    ): Pair<List<Pair<Double, Double>>, AheadWarning?> {
        // Look about 2.5 minutes ahead, between 1 and 6 km.
        val maxKm = (speedMps * 150 / 1000).coerceIn(1.0, 6.0)
        val steps = 8
        val now = engine.targetAt(lat, lon, station, p)
        val profile = (1..steps).map { i ->
            val dist = maxKm * i / steps
            val (la, lo) = Geo.destination(lat, lon, headingDeg, dist)
            dist to engine.targetAt(la, lo, station, p, 0.3)
        }
        val okNow = now >= Level.PATCHY_DB
        val warning = if (okNow) {
            profile.firstOrNull { it.second < Level.PATCHY_DB }?.let { AheadWarning(AheadWarning.Kind.DROPPING, it.first) }
        } else {
            profile.firstOrNull { it.second >= Level.GOOD_DB }?.let { AheadWarning(AheadWarning.Kind.RECOVERING, it.first) }
        }
        return profile to warning
    }
}
