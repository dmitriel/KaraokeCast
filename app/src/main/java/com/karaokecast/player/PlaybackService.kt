package com.karaokecast.player

import androidx.annotation.OptIn
import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import com.karaokecast.App
import com.karaokecast.R
import com.karaokecast.data.Prefs
import com.karaokecast.ui.MainActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Foreground service that keeps the mic + music running while the screen is off. */
@OptIn(UnstableApi::class)
class PlaybackService : Service() {
    private val scope = MainScope()
    private var currentType = -1
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    // MissingPermission: checked in hasNotificationPermission(). WakelockTimeout: the locks live exactly
    // as long as this foreground service and are released in onDestroy().
    @android.annotation.SuppressLint("MissingPermission", "WakelockTimeout")
    override fun onCreate() {
        super.onCreate()
        running = true
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        // Keep the CPU awake (screen off) and Wi-Fi in low-latency mode for the Chromecast stream.
        cpuLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KaraokeCast:playback").apply {
            setReferenceCounted(false); acquire()
        }
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wifi.createWifiLock(
            if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "KaraokeCast:cast",
        ).apply { setReferenceCounted(false); acquire() }
        scope.launch {
            combine(Karaoke.state, Karaoke.mic.running) { s, m -> s to m }.collect { (s, m) ->
                if (hasNotificationPermission()) {
                    NotificationManagerCompat.from(this@PlaybackService).notify(ID, build(s, m))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Karaoke.shutdown()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        var type = 0
        if (Build.VERSION.SDK_INT >= 30) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            val micAllowed = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (micAllowed && Prefs.mix.value.micEnabled) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (type == currentType) return START_NOT_STICKY // already in the foreground with these types
        val n = build(Karaoke.state.value, Karaoke.mic.running.value)
        try {
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, n, type) else startForeground(ID, n)
            currentType = type
        } catch (e: Exception) {
            Log.w("PlaybackService", "startForeground failed", e)
            if (currentType < 0) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun hasNotificationPermission() = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @Suppress("MissingPermission")
    private fun build(s: PlayerState, micOn: Boolean): Notification {
        val where = s.castDevice?.let { "on $it" } ?: "on this phone"
        val text = buildList {
            s.current?.let { add("${s.status.name.lowercase().replaceFirstChar { c -> c.uppercase() }} $where") }
            if (micOn) add("mic on")
        }.joinToString(" · ").ifEmpty { "Ready" }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, PlaybackService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, App.CH_PLAYBACK)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(s.current?.title ?: "KaraokeCast")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            )
            .addAction(0, "Stop", stop)
            .build()
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        runCatching { cpuLock?.release() }
        runCatching { wifiLock?.release() }
        super.onDestroy()
    }

    companion object {
        private const val ID = 1
        private const val ACTION_STOP = "stop"
        @Volatile private var running = false

        /** Starts or stops the service to match whether the engine is doing anything. */
        fun refresh(ctx: Context) {
            val active = Karaoke.isActive
            try {
                val i = Intent(ctx, PlaybackService::class.java)
                // Once running (and in the foreground) a plain start just updates the service types.
                if (active) { if (running) ctx.startService(i) else ctx.startForegroundService(i) }
                else if (running) ctx.stopService(Intent(ctx, PlaybackService::class.java))
            } catch (e: Exception) {
                // Starting a foreground service from the background is not allowed on newer Android.
                Log.w("PlaybackService", "refresh failed", e)
            }
        }
    }
}
