package com.bedroomcode.dabsmith.core

import kotlin.math.*

enum class Terrain(val label: String) {
    OPEN("Open countryside / motorways"),
    MIXED("Mixed (default)"),
    HILLY("Hilly or built-up"),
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
    /** Ground height of the listener in metres above sea level, if known. */
    val groundM: Double = 100.0,
)

/**
 * Predicts DAB field strength using the Okumura-Hata model (valid roughly 150-1500 MHz),
 * capped at free-space level, with Ofcom's directional antenna patterns.
 * It ignores the exact shape of hills between you and the mast, so treat it as an estimate.
 */
object Propagation {
    fun fieldDb(tx: TxSite, lat: Double, lon: Double, p: ModelParams): Double {
        val d = max(Geo.distanceKm(tx.lat, tx.lon, lat, lon), 0.2)
        return fieldAt(tx, d, Geo.bearingDeg(tx.lat, tx.lon, lat, lon), p)
    }

    fun fieldAt(tx: TxSite, dKm: Double, bearingFromTx: Double, p: ModelParams): Double {
        val f = tx.freqMHz
        val logF = log10(f)
        // Mast height above the listener: aerial height plus half of any height advantage of the site.
        val hb = (tx.aeHeightM + 0.5 * max(0.0, tx.siteHeightM - p.groundM)).coerceIn(20.0, 400.0)
        val logHb = log10(hb)
        val hm = 1.5
        val aHm = (1.1 * logF - 0.7) * hm - (1.56 * logF - 0.8)
        val logD = log10(dKm)
        val urban = 69.55 + 26.16 * logF - 13.82 * logHb - aHm + (44.9 - 6.55 * logHb) * logD
        val suburban = urban - 2 * log10(f / 28).pow(2) - 5.4
        val open = urban - 4.78 * logF.pow(2) + 18.33 * logF - 40.94
        val loss = when (p.terrain) {
            Terrain.HILLY -> urban
            Terrain.MIXED -> suburban
            // Pure Hata "open" is far too optimistic for UK roads, so use halfway.
            Terrain.OPEN -> (suburban + open) / 2
        }
        val erpDbW = 10 * log10(tx.erpW) - patternLoss(tx, bearingFromTx)
        val eirpDbm = erpDbW + 30 + 2.15
        val hata = eirpDbm - loss + 20 * logF + 77.2
        val freeSpace = 106.9 + (erpDbW - 30) - 20 * logD
        return min(hata, freeSpace) + p.offsetDb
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

    private fun nearby(lat: Double, lon: Double, extraKm: Double = 0.0): List<TxSite> {
        val r = maxRangeKm + extraKm
        val dLat = r / 111.0
        val dLon = r / (111.0 * cos(Math.toRadians(lat)))
        return sites.filter { abs(it.lat - lat) < dLat && abs(it.lon - lon) < dLon }
    }

    fun evaluate(lat: Double, lon: Double, p: ModelParams): Snapshot {
        val groups = HashMap<String, MutableList<Pair<TxSite, Double>>>()
        for (tx in nearby(lat, lon)) {
            val d = Geo.distanceKm(tx.lat, tx.lon, lat, lon)
            if (d > maxRangeKm) continue
            val e = Propagation.fieldAt(tx, max(d, 0.2), Geo.bearingDeg(tx.lat, tx.lon, lat, lon), p)
            groups.getOrPut(tx.ensembleKey) { ArrayList() }.add(tx to e)
        }
        val ensembles = groups.values.map { list ->
            // Sites in one ensemble share a frequency (single-frequency network), so their power adds.
            val total = 10 * log10(list.sumOf { 10.0.pow(it.second / 10) })
            val (bestTx, _) = list.maxBy { it.second }
            EnsembleSignal(
                key = bestTx.ensembleKey,
                name = bestTx.ensembleName,
                block = bestTx.block,
                fieldDb = total,
                bestSite = bestTx.siteName,
                bestSiteKm = Geo.distanceKm(bestTx.lat, bestTx.lon, lat, lon),
                services = list.flatMap { it.first.services }.distinct(),
            )
        }.sortedByDescending { it.fieldDb }

        val stations = HashMap<String, StationSignal>()
        for (e in ensembles) for (s in e.services) {
            val k = s.lowercase()
            val cur = stations[k]
            if (cur == null || e.fieldDb > cur.fieldDb) stations[k] = StationSignal(s, e.fieldDb, e.name)
        }
        return Snapshot(lat, lon, ensembles, stations.values.sortedByDescending { it.fieldDb })
    }

    /**
     * Fast grid for the map: best signal per cell for one station (or any multiplex if null).
     * Returns rows*cols values in dBµV/m, row 0 = north.
     */
    fun grid(
        north: Double, south: Double, west: Double, east: Double,
        cols: Int, rows: Int, station: String?, p: ModelParams,
    ): DoubleArray {
        val cLat = (north + south) / 2
        val cLon = (west + east) / 2
        val spanKm = Geo.distanceKm(north, west, south, east) / 2
        var cand = nearby(cLat, cLon, spanKm)
        if (station != null) cand = cand.filter { tx -> tx.services.any { it.equals(station, true) } }
        val byEnsemble = cand.groupBy { it.ensembleKey }.values.toList()
        val out = DoubleArray(rows * cols) { -99.0 }
        for (r in 0 until rows) {
            val lat = north - (north - south) * (r + 0.5) / rows
            for (c in 0 until cols) {
                val lon = west + (east - west) * (c + 0.5) / cols
                var best = -99.0
                for (group in byEnsemble) {
                    var sum = 0.0
                    for (tx in group) {
                        val d = Geo.distanceKm(tx.lat, tx.lon, lat, lon)
                        if (d > maxRangeKm) continue
                        val e = Propagation.fieldAt(tx, max(d, 0.2), Geo.bearingDeg(tx.lat, tx.lon, lat, lon), p)
                        sum += 10.0.pow(e / 10)
                    }
                    if (sum > 0) best = max(best, 10 * log10(sum))
                }
                out[r * cols + c] = best
            }
        }
        return out
    }

    /** Signal for one target at a single point (used for look-ahead). */
    fun targetAt(lat: Double, lon: Double, station: String?, p: ModelParams): Double =
        evaluate(lat, lon, p).targetDb(station)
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
            dist to engine.targetAt(la, lo, station, p)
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
