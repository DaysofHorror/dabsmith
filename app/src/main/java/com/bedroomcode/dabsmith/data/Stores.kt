package com.bedroomcode.dabsmith.data

import android.content.Context
import android.net.Uri
import com.bedroomcode.dabsmith.core.CoverageEngine
import com.bedroomcode.dabsmith.core.Heard
import com.bedroomcode.dabsmith.core.LogPoint
import com.bedroomcode.dabsmith.core.Level
import com.bedroomcode.dabsmith.core.Terrain
import com.bedroomcode.dabsmith.core.TxParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset

const val DEFAULT_OFCOM_URL =
    "https://www.ofcom.org.uk/siteassets/resources/documents/spectrum/tv-transmitter-guidance/tech-parameters/txparamsdab.csv"

/** Downloads, caches and loads Ofcom's DAB transmitter list. */
class TxRepository(private val ctx: Context, private val settings: Settings) {
    private val file = File(ctx.filesDir, "txparamsdab.csv")
    private val cp1252: Charset = Charset.forName("windows-1252")

    sealed interface State {
        data object Empty : State
        data object Loading : State
        data class Ready(val engine: CoverageEngine, val updatedMs: Long) : State
        data class Error(val message: String, val engine: CoverageEngine? = null) : State
    }

    private val _state = MutableStateFlow<State>(State.Empty)
    val state: StateFlow<State> = _state

    val engine: CoverageEngine?
        get() = when (val s = _state.value) {
            is State.Ready -> s.engine
            is State.Error -> s.engine
            else -> null
        }

    /** Load the cached file, downloading it if missing or older than 30 days. */
    suspend fun init() {
        if (file.exists()) {
            loadFromDisk()
            val ageDays = (System.currentTimeMillis() - file.lastModified()) / 86_400_000L
            if (ageDays > 30) refresh()
        } else refresh()
    }

    suspend fun refresh() {
        val old = engine
        _state.value = State.Loading
        try {
            val bytes = withContext(Dispatchers.IO) {
                val conn = URL(settings.dataUrl.value).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android) Dabsmith/1.0")
                try {
                    if (conn.responseCode !in 200..299) error("Ofcom returned HTTP ${conn.responseCode}")
                    conn.inputStream.use { it.readBytes() }
                } finally { conn.disconnect() }
            }
            acceptBytes(bytes)
        } catch (e: Exception) {
            _state.value = State.Error("Couldn't download the transmitter list: ${e.message}", old)
        }
    }

    suspend fun importFrom(uri: Uri) {
        val old = engine
        _state.value = State.Loading
        try {
            val bytes = withContext(Dispatchers.IO) {
                ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("Couldn't open the file")
            }
            acceptBytes(bytes)
        } catch (e: Exception) {
            _state.value = State.Error("Import failed: ${e.message}", old)
        }
    }

    private suspend fun acceptBytes(bytes: ByteArray) {
        val engine = withContext(Dispatchers.Default) { CoverageEngine(TxParser.parse(String(bytes, cp1252))) }
        withContext(Dispatchers.IO) { file.writeBytes(bytes) }
        _state.value = State.Ready(engine, file.lastModified())
    }

    private suspend fun loadFromDisk() {
        _state.value = State.Loading
        try {
            val engine = withContext(Dispatchers.Default) {
                CoverageEngine(TxParser.parse(String(file.readBytes(), cp1252)))
            }
            _state.value = State.Ready(engine, file.lastModified())
        } catch (e: Exception) {
            _state.value = State.Error("Saved transmitter list is unreadable: ${e.message}")
        }
    }
}

data class ReceptionLog(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val station: String?,
    val heard: Heard,
    /** What the model predicted here, before any calibration offset. */
    val predictedDb: Double,
) {
    fun toPoint() = LogPoint(lat, lon, station, heard)
}

/** The user's own reception reports, saved as JSON. Used to correct predictions. */
class LogStore(ctx: Context) {
    private val file = File(ctx.filesDir, "reception_log.json")
    private val _logs = MutableStateFlow(load())
    val logs: StateFlow<List<ReceptionLog>> = _logs

    fun add(entry: ReceptionLog) { _logs.value = _logs.value + entry; save() }
    fun remove(entry: ReceptionLog) { _logs.value = _logs.value - entry; save() }
    fun clear() { _logs.value = emptyList(); save() }

    /**
     * Learned offset (dB) that best lines predictions up with what was actually heard.
     * Local learning fixes individual spots, so this only kicks in with 8+ reports and stays within ±10 dB.
     */
    fun learnedOffset(): Double {
        val suggestions = _logs.value.map { l ->
            when (l.heard) {
                Heard.CLEAR -> if (l.predictedDb >= Level.GOOD_DB + 2) 0.0 else Level.GOOD_DB + 2 - l.predictedDb
                Heard.BREAKING -> (Level.GOOD_DB + Level.PATCHY_DB) / 2 - l.predictedDb
                Heard.LOST -> if (l.predictedDb <= Level.PATCHY_DB - 2) 0.0 else Level.PATCHY_DB - 2 - l.predictedDb
            }
        }.sorted()
        if (suggestions.size < 8) return 0.0
        val mid = suggestions.size / 2
        val median = if (suggestions.size % 2 == 1) suggestions[mid] else (suggestions[mid - 1] + suggestions[mid]) / 2
        return median.coerceIn(-10.0, 10.0)
    }

    private fun load(): List<ReceptionLog> = try {
        if (!file.exists()) emptyList() else {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ReceptionLog(
                    o.getLong("t"), o.getDouble("lat"), o.getDouble("lon"),
                    if (o.isNull("station")) null else o.getString("station"),
                    Heard.valueOf(o.getString("heard")), o.getDouble("pred"),
                )
            }
        }
    } catch (_: Exception) { emptyList() }

    private fun save() {
        val arr = JSONArray()
        _logs.value.forEach { l ->
            arr.put(JSONObject().apply {
                put("t", l.timeMs); put("lat", l.lat); put("lon", l.lon)
                put("station", l.station ?: JSONObject.NULL)
                put("heard", l.heard.name); put("pred", l.predictedDb)
            })
        }
        file.writeText(arr.toString())
    }
}

/** App settings backed by SharedPreferences, exposed as StateFlows. */
class Settings(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("dabsmith", Context.MODE_PRIVATE)

    val listening = MutableStateFlow(prefs.getString("listening", null))
    val terrain = MutableStateFlow(
        runCatching { Terrain.valueOf(prefs.getString("terrain", Terrain.MIXED.name)!!) }.getOrDefault(Terrain.MIXED)
    )
    val manualOffset = MutableStateFlow(prefs.getFloat("offset", 0f).toDouble())
    val autoCalibrate = MutableStateFlow(prefs.getBoolean("autocal", true))
    val spokenWarnings = MutableStateFlow(prefs.getBoolean("spoken", true))
    val keepScreenOn = MutableStateFlow(prefs.getBoolean("screen_on", true))
    val dataUrl = MutableStateFlow(prefs.getString("url", DEFAULT_OFCOM_URL)!!)
    val useTerrain = MutableStateFlow(prefs.getBoolean("terrain_on", true))

    fun setListening(v: String?) { listening.value = v; prefs.edit().putString("listening", v).apply() }
    fun setTerrain(v: Terrain) { terrain.value = v; prefs.edit().putString("terrain", v.name).apply() }
    fun setManualOffset(v: Double) { manualOffset.value = v; prefs.edit().putFloat("offset", v.toFloat()).apply() }
    fun setAutoCalibrate(v: Boolean) { autoCalibrate.value = v; prefs.edit().putBoolean("autocal", v).apply() }
    fun setSpokenWarnings(v: Boolean) { spokenWarnings.value = v; prefs.edit().putBoolean("spoken", v).apply() }
    fun setKeepScreenOn(v: Boolean) { keepScreenOn.value = v; prefs.edit().putBoolean("screen_on", v).apply() }
    fun setUseTerrain(v: Boolean) { useTerrain.value = v; prefs.edit().putBoolean("terrain_on", v).apply() }
    fun setDataUrl(v: String) { dataUrl.value = v; prefs.edit().putString("url", v).apply() }
}
