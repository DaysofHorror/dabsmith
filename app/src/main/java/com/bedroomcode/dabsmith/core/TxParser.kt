package com.bedroomcode.dabsmith.core

/** One DAB multiplex (ensemble) radiated from one transmitter site. */
class TxSite(
    val ensembleKey: String,
    val ensembleName: String,
    val block: String,
    val freqMHz: Double,
    val siteName: String,
    val lat: Double,
    val lon: Double,
    val siteHeightM: Double,
    val aeHeightM: Double,
    val erpW: Double,
    /** 36 values: dB of loss at bearings 0,10..350 from the transmitter, or null if omnidirectional. */
    val patternDb: FloatArray?,
    val services: List<String>,
)

/**
 * Parses Ofcom's "TxParams DAB" CSV (txparamsdab.csv).
 * Columns are found by header name, so small layout changes from Ofcom don't break it.
 */
object TxParser {

    fun parse(text: String): List<TxSite> {
        val rows = Csv.parse(text)
        val headerIdx = rows.indexOfFirst { r ->
            val lower = r.map { clean(it).lowercase() }
            "ensemble" in lower && "site" in lower
        }
        require(headerIdx >= 0) { "This doesn't look like Ofcom's DAB transmitter file (no header row found)." }
        val header = rows[headerIdx].map { clean(it).lowercase() }

        fun col(pred: (String) -> Boolean) = header.indexOfFirst(pred)
        val cEnsemble = col { it == "ensemble" }
        val cEid = col { it == "eid" }
        val cSite = col { it == "site" }
        val cFreq = col { it.startsWith("freq") }
        val cBlock = col { it == "block" }
        val cSiteHt = col { it == "site height" }
        val cAeHt = col { it.contains("ae ht") }
        val cErp = col { it.contains("erp total") }.let { if (it >= 0) it else col { it.contains("erp") } }
        val cLat = col { it == "lat" }
        val cLon = col { it == "long" || it == "lon" }
        val serviceCols = header.indices.filter { header[it].startsWith("serv label") }
        val bearingCols = (0 until 36).map { i -> header.indexOf((i * 10).toString()) }
        val hasPattern = bearingCols.all { it >= 0 }

        require(cEnsemble >= 0 && cSite >= 0 && cLat >= 0 && cLon >= 0 && cErp >= 0) {
            "Ofcom's file layout has changed: couldn't find the ensemble, site, ERP or Lat/Long columns."
        }

        val out = ArrayList<TxSite>()
        for (r in rows.subList(headerIdx + 1, rows.size)) {
            fun get(c: Int) = if (c in r.indices) clean(r[c]) else ""
            val lat = get(cLat).toDoubleOrNull() ?: continue
            val lon = get(cLon).toDoubleOrNull() ?: continue
            if (lat !in 49.0..61.5 || lon !in -9.0..2.5) continue
            val erp = parseErpWatts(get(cErp)) ?: continue
            if (erp <= 0.0) continue
            val name = get(cEnsemble)
            if (name.isBlank()) continue
            val eid = get(cEid)
            val pattern = if (hasPattern) {
                val vals = bearingCols.map { get(it).replace(',', '.').toFloatOrNull() }
                if (vals.all { it != null }) {
                    val v = vals.map { it!! }
                    // Ofcom gives loss in dB relative to the main beam, so the smallest should be ~0.
                    if (v.min() in -0.5f..1.0f && v.max() <= 45f) v.toFloatArray() else null
                } else null
            } else null
            val services = serviceCols.map { get(it) }.filter { it.isNotBlank() }.distinct()
            out += TxSite(
                ensembleKey = if (eid.isNotBlank()) "$eid|$name" else name,
                ensembleName = name,
                block = if (cBlock >= 0) get(cBlock) else "",
                freqMHz = (if (cFreq >= 0) get(cFreq).replace(',', '.').toDoubleOrNull() else null) ?: 210.0,
                siteName = get(cSite),
                lat = lat, lon = lon,
                siteHeightM = (if (cSiteHt >= 0) get(cSiteHt).toDoubleOrNull() else null) ?: 100.0,
                aeHeightM = (if (cAeHt >= 0) get(cAeHt).toDoubleOrNull() else null) ?: 30.0,
                erpW = erp,
                patternDb = pattern,
                services = services,
            )
        }
        require(out.isNotEmpty()) { "No usable DAB transmitters found in the file." }

        // Safety net: if Ofcom ever switches ERP to kW, every value would be tiny.
        val maxErp = out.maxOf { it.erpW }
        if (maxErp < 100.0) {
            return out.map {
                TxSite(it.ensembleKey, it.ensembleName, it.block, it.freqMHz, it.siteName, it.lat, it.lon,
                    it.siteHeightM, it.aeHeightM, it.erpW * 1000.0, it.patternDb, it.services)
            }
        }
        return out
    }

    private fun clean(s: String) = s.replace("\uFEFF", "").trim()

    /**
     * Ofcom writes ERP in watts with '.' for thousands and ',' for decimals,
     * e.g. "9.549,926" = 9549.9 W and "0.085,000" = 85 W.
     */
    fun parseErpWatts(raw: String): Double? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        return s.replace(".", "").replace(',', '.').toDoubleOrNull()
    }
}

/** Small RFC-4180 style CSV reader (quoted fields, doubled quotes, CRLF). */
object Csv {
    fun parse(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < n && text[i + 1] == '"') { field.append('"'); i++ } else inQuotes = false
                } else field.append(c)
            } else when (c) {
                '"' -> inQuotes = true
                ',' -> { row.add(field.toString()); field.setLength(0) }
                '\r' -> {}
                '\n' -> { row.add(field.toString()); field.setLength(0); rows.add(row); row = ArrayList() }
                else -> field.append(c)
            }
            i++
        }
        if (field.isNotEmpty() || row.isNotEmpty()) { row.add(field.toString()); rows.add(row) }
        return rows
    }
}
