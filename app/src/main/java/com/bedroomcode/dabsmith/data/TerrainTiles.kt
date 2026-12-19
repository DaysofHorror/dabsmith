package com.bedroomcode.dabsmith.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import com.bedroomcode.dabsmith.core.TerrainProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

/**
 * Ground heights from the free AWS Terrain Tiles (Terrarium PNG, zoom 10, about 90 m per pixel in the UK).
 * Tiles download on demand, are kept on the phone, and are decoded into memory as needed.
 */
class TerrainTiles(ctx: Context, private val scope: CoroutineScope) : TerrainProvider {
    companion object {
        const val ZOOM = 10
        private const val SIZE = 256
        private const val URL_TEMPLATE = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/%d/%d/%d.png"
    }

    private val dir = File(ctx.filesDir, "terrain/$ZOOM").apply { mkdirs() }
    private val memory = LruCache<Long, ShortArray>(160)
    private val pending: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val failedAt = ConcurrentHashMap<Long, Long>()
    private val queue = Channel<Long>(Channel.UNLIMITED)
    @Volatile private var dirty = false

    private val _version = MutableStateFlow(0)
    /** Goes up whenever new tiles arrive, so predictions can be redone. */
    val version: StateFlow<Int> = _version
    private val _downloading = MutableStateFlow(0)
    val downloading: StateFlow<Int> = _downloading

    init {
        repeat(4) { scope.launch(Dispatchers.IO) { for (key in queue) download(key) } }
        scope.launch {
            while (isActive) {
                delay(2000)
                if (dirty) { dirty = false; _version.value++ }
            }
        }
    }

    private fun key(x: Int, y: Int) = (x.toLong() shl 32) or (y.toLong() and 0xffffffffL)
    private fun file(x: Int, y: Int) = File(dir, "${x}_$y.png")

    override fun elevation(lat: Double, lon: Double): Float {
        val n = (1 shl ZOOM) * SIZE.toDouble()
        val fx = (lon + 180.0) / 360.0 * n
        val latR = Math.toRadians(lat.coerceIn(-85.0, 85.0))
        val fy = (1 - ln(tan(latR) + 1 / cos(latR)) / PI) / 2 * n
        val tx = (fx / SIZE).toInt()
        val ty = (fy / SIZE).toInt()
        val px = (fx - tx * SIZE).toInt().coerceIn(0, SIZE - 1)
        val py = (fy - ty * SIZE).toInt().coerceIn(0, SIZE - 1)
        val tile = tile(tx, ty) ?: return Float.NaN
        return tile[py * SIZE + px].toFloat()
    }

    private fun tile(x: Int, y: Int): ShortArray? {
        val k = key(x, y)
        memory.get(k)?.let { return it }
        val f = file(x, y)
        if (f.exists()) {
            val decoded = decode(f)
            if (decoded != null) { memory.put(k, decoded); return decoded }
            f.delete()
        }
        request(k)
        return null
    }

    private fun request(k: Long) {
        val failed = failedAt[k]
        if (failed != null && System.currentTimeMillis() - failed < 60_000) return
        if (pending.add(k)) {
            _downloading.value = pending.size
            queue.trySend(k)
        }
    }

    private fun decode(f: File): ShortArray? {
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPremultiplied = false
        }
        val bmp = BitmapFactory.decodeFile(f.path, opts) ?: return null
        if (bmp.width != SIZE || bmp.height != SIZE) { bmp.recycle(); return null }
        val px = IntArray(SIZE * SIZE)
        bmp.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        bmp.recycle()
        // Terrarium: metres = (R*256 + G + B/256) - 32768
        return ShortArray(px.size) { i ->
            val c = px[i]
            val m = ((c shr 16) and 0xff) * 256 + ((c shr 8) and 0xff) + (c and 0xff) / 256.0 - 32768
            m.roundToInt().coerceIn(-500, 5000).toShort()
        }
    }

    private fun download(k: Long) {
        val x = (k shr 32).toInt()
        val y = k.toInt()
        try {
            val conn = URL(URL_TEMPLATE.format(ZOOM, x, y)).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "Dabsmith/1.2 (Android)")
            val bytes = try {
                if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
                conn.inputStream.use { it.readBytes() }
            } finally { conn.disconnect() }
            val tmp = File(dir, "${x}_$y.tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(file(x, y))
            failedAt.remove(k)
            dirty = true
        } catch (_: Exception) {
            failedAt[k] = System.currentTimeMillis()
        } finally {
            pending.remove(k)
            _downloading.value = pending.size
        }
    }

    fun cacheInfo(): Pair<Int, Long> {
        val files = dir.listFiles { f -> f.name.endsWith(".png") } ?: emptyArray()
        return files.size to files.sumOf { it.length() }
    }

    fun clearCache() {
        memory.evictAll()
        dir.listFiles()?.forEach { it.delete() }
        _version.value++
    }
}
