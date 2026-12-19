package com.bedroomcode.dabsmith.location

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.bedroomcode.dabsmith.R
import com.bedroomcode.dabsmith.core.AheadWarning
import com.bedroomcode.dabsmith.core.Heard
import com.bedroomcode.dabsmith.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Drive mode: keeps GPS running with the screen off or another app on top,
 * and speaks a warning before a predicted dead zone.
 */
class DriveService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_LOG_LOST = "log_lost"
        const val ACTION_LOG_CLEAR = "log_clear"
        private const val CHANNEL_STATUS = "drive"
        private const val CHANNEL_ALERT = "alerts"
        private const val NOTIF_ID = 42

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running

        fun start(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, DriveService::class.java).setAction(ACTION_START)
        )
        fun stop(ctx: Context) = ctx.startService(Intent(ctx, DriveService::class.java).setAction(ACTION_STOP))
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lastKind: AheadWarning.Kind? = null
    private var lastSpokenMs = 0L
    private var started = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
        createChannels()
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.setLanguage(Locale.UK)
            ttsReady = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_LOG_LOST -> AppGraph.logNow(Heard.LOST)
            ACTION_LOG_CLEAR -> AppGraph.logNow(Heard.CLEAR)
        }
        if (!started) {
            started = true
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
            ServiceCompat.startForeground(this, NOTIF_ID, buildStatus("Starting…"), type)
            _running.value = true
            AppGraph.location.acquire()
            scope.launch { AppGraph.live.collect { onLive(it) } }
        }
        return START_STICKY
    }

    private fun onLive(s: LiveState) {
        val target = AppGraph.settings.listening.value
        val label = target ?: "DAB"
        val snap = s.snapshot
        val ahead = s.ahead
        val text = when {
            snap == null -> "Waiting for GPS…"
            ahead != null && ahead.kind == AheadWarning.Kind.DROPPING ->
                "$label likely to drop in ${kmToMilesText(ahead.distanceKm)}"
            ahead != null -> "$label back in ~${kmToMilesText(ahead.distanceKm)}"
            else -> {
                val lvl = if (target != null) snap.station(target)?.level?.label ?: "Not here" else snap.best?.level?.label ?: "No signal"
                "$label: $lvl · ${snap.usableStations} stations usable"
            }
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildStatus(text))

        val kind = ahead?.kind
        val now = System.currentTimeMillis()
        if (ahead != null && kind != lastKind && now - lastSpokenMs > 60_000) {
            val miles = kmToMilesText(ahead.distanceKm)
            val msg = if (kind == AheadWarning.Kind.DROPPING)
                "Heads up. $label signal likely to drop in about $miles."
            else "$label should be back in about $miles."
            if (AppGraph.settings.spokenWarnings.value && ttsReady) {
                tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "ahead")
            }
            lastSpokenMs = now
        }
        lastKind = kind
    }

    private fun buildStatus(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        fun action(a: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, DriveService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Dabsmith drive mode")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Lost signal", action(ACTION_LOG_LOST, 1))
            .addAction(0, "Clear", action(ACTION_LOG_CLEAR, 2))
            .addAction(0, "Stop", action(ACTION_STOP, 3))
            .build()
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_STATUS, "Drive mode", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALERT, "Dead zone alerts", NotificationManager.IMPORTANCE_HIGH))
    }

    override fun onDestroy() {
        scope.cancel()
        if (started) AppGraph.location.release()
        _running.value = false
        tts?.shutdown()
        super.onDestroy()
    }
}
