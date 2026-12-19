package com.bedroomcode.dabsmith.core

import kotlin.math.*

/** Ground height source. Returns NaN when that bit of ground isn't downloaded yet. */
interface TerrainProvider {
    fun elevation(lat: Double, lon: Double): Float
}

enum class Heard(val label: String) { CLEAR("Clear"), BREAKING("Breaking up"), LOST("Lost") }

/** A reception report, as the core model sees it. */
data class LogPoint(val lat: Double, val lon: Double, val station: String?, val heard: Heard)

/**
 * Terrain-aware path loss: plane-earth / free-space base, minus knife-edge diffraction
 * over the real ground profile (Deygout method, up to 3 edges, ITU-R P.526 J(v)).
 */
object TerrainPath {
    private const val EFFECTIVE_EARTH_M = 6_371_000.0 * 4.0 / 3.0
    const val RX_HEIGHT_M = 1.5

    /** Result for one transmitter site to one receiver point. */
    class Path(val diffractionDb: Double, val txAboveRxM: Double, val rxGroundM: Double)

    /**
     * Returns null if any of the ground along the path isn't available yet.
     * [stepKm] controls sampling (0.15 for live readings, coarser for the map).
     */
    fun path(
        dem: TerrainProvider, txLat: Double, txLon: Double, txGroundM: Double, txAerialM: Double,
        rxLat: Double, rxLon: Double, freqMHz: Double, stepKm: Double,
    ): Path? {
        val dKm = Geo.distanceKm(txLat, txLon, rxLat, rxLon)
        val rxGround = dem.elevation(rxLat, rxLon)
        if (rxGround.isNaN()) return null
        val txTop = txGroundM + txAerialM
        val rxTop = rxGround + RX_HEIGHT_M
        val txAbove = txTop - rxGround
        if (dKm < 0.3) return Path(0.0, txAbove, rxGround.toDouble())

        val n = (dKm / stepKm).toInt().coerceIn(8, 900)
        val dM = dKm * 1000.0
        val x = DoubleArray(n + 1) { dM * it / n }
        val h = DoubleArray(n + 1)
        h[0] = txTop; h[n] = rxTop
        for (i in 1 until n) {
            val t = i.toDouble() / n
            val la = txLat + (rxLat - txLat) * t
            val lo = txLon + (rxLon - txLon) * t
            val g = dem.elevation(la, lo)
            if (g.isNaN()) return null
            // Earth bulge with 4/3 effective radius, added to the ground.
            h[i] = g + x[i] * (dM - x[i]) / (2 * EFFECTIVE_EARTH_M)
        }
        val lambda = 299.792458 / freqMHz
        val loss = deygout(x, h, 0, n, h[0], h[n], lambda, 0).coerceIn(0.0, 50.0)
        return Path(loss, txAbove, rxGround.toDouble())
    }

    private fun deygout(
        x: DoubleArray, h: DoubleArray, a: Int, b: Int, ha: Double, hb: Double, lambda: Double, depth: Int,
    ): Double {
        if (b - a < 2) return 0.0
        var bestV = -1e9
        var bestI = -1
        val span = x[b] - x[a]
        for (i in a + 1 until b) {
            val d1 = x[i] - x[a]
            val d2 = x[b] - x[i]
            val line = ha + (hb - ha) * d1 / span
            val clearance = h[i] - line
            val v = clearance * sqrt(2 * (d1 + d2) / (lambda * d1 * d2))
            if (v > bestV) { bestV = v; bestI = i }
        }
        if (bestI < 0 || bestV <= -0.78) return 0.0
        var loss = j(bestV)
        if (depth < 1 && bestV > 0) {
            loss += deygout(x, h, a, bestI, ha, h[bestI], lambda, depth + 1)
            loss += deygout(x, h, bestI, b, h[bestI], hb, lambda, depth + 1)
        }
        return loss
    }

    /** ITU-R P.526 single knife-edge loss. */
    fun j(v: Double): Double =
        if (v <= -0.78) 0.0 else 6.9 + 20 * log10(sqrt((v - 0.1).pow(2) + 1) + v - 0.1)
}

/** Pulls predictions towards what the user actually heard within a few hundred metres. */
object LocalLearning {
    const val RADIUS_KM = 0.4

    fun relevant(logs: List<LogPoint>, station: String?, anyMode: Boolean): List<LogPoint> =
        if (anyMode) logs else logs.filter { it.station == null || it.station.equals(station, true) }

    fun adjust(db: Double, lat: Double, lon: Double, logs: List<LogPoint>): Double {
        if (logs.isEmpty()) return db
        var wSum = 0.0
        var target = 0.0
        val dLat = RADIUS_KM / 111.0
        for (l in logs) {
            if (abs(l.lat - lat) > dLat) continue
            val d = Geo.distanceKm(lat, lon, l.lat, l.lon)
            if (d >= RADIUS_KM) continue
            val w = 1 - d / RADIUS_KM
            val want = when (l.heard) {
                Heard.CLEAR -> max(db, Level.GOOD_DB + 4)
                Heard.BREAKING -> (Level.GOOD_DB + Level.PATCHY_DB) / 2
                Heard.LOST -> min(db, Level.PATCHY_DB - 6)
            }
            wSum += w; target += w * want
        }
        if (wSum == 0.0) return db
        val strength = min(1.0, wSum)
        return db + (target / wSum - db) * strength
    }
}
