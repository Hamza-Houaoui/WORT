package com.metrowin.launcher.kdeconnect

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.metrowin.launcher.R

/**
 * Foreground service (`foregroundServiceType="dataSync"`) keeping KDE Connect port 1716 alive
 * in the background, handling pair request notifications and Find My Phone ringing.
 */
class KdeConnectService : Service(), KdeConnectManager.ServiceCallbacks {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var ringPlayer: MediaPlayer? = null
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var explicitStop = false
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var chargingWakeLock: android.os.PowerManager.WakeLock? = null
    private var powerReceiver: BroadcastReceiver? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            KdeConnectManager.broadcastBattery()
        }
    }

    private val autoStopRing = Runnable { stopRingtone() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
        startAsForeground(running = true, connectedCount = 0)
        KdeConnectManager.attachAndStart(this, this)
        registerReceivers()
        acquireHybridLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                explicitStop = true
                stopRingtone()
                KdeConnectManager.detachAndStop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_RING -> KdeConnectManager.stopLocalRing()
            ACTION_ACCEPT_PAIR -> intent.getStringExtra(EXTRA_DEVICE_ID)?.let { KdeConnectManager.acceptPair(this, it) }
            ACTION_DECLINE_PAIR -> intent.getStringExtra(EXTRA_DEVICE_ID)?.let { KdeConnectManager.declinePair(this, it) }
            ACTION_SCAN -> KdeConnectManager.scanNow()
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 stops dataSync FGS after 6h; drop FGS cleanly without tearing down port 1716 in-process.
        Log.w(TAG, "Foreground service timeout reached for type=$fgsType; dropping FGS while keeping port 1716 alive")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        unregisterReceivers()
        releaseHybridLocks()
        stopRingtone()
        if (explicitStop) KdeConnectManager.detachAndStop()
        KdeConnectManager.detachCallbacks(this)
        super.onDestroy()
    }

    private fun acquireHybridLocks() {
        val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = runCatching {
            wm?.createWifiLock(mode, "WinLauncher:KdeWifi")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()

        updateChargingWakeLock(isDeviceCharging(this))
        val pr = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_POWER_CONNECTED -> updateChargingWakeLock(true)
                    Intent.ACTION_POWER_DISCONNECTED -> updateChargingWakeLock(false)
                }
            }
        }
        powerReceiver = pr
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(pr, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(pr, filter)
            }
        }
    }

    private fun updateChargingWakeLock(charging: Boolean) {
        if (charging) {
            if (chargingWakeLock == null) {
                val pm = applicationContext.getSystemService(android.os.PowerManager::class.java)
                chargingWakeLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "WinLauncher:ChargingKeepAlive")?.apply {
                    setReferenceCounted(false)
                }
            }
            runCatching { if (chargingWakeLock?.isHeld == false) chargingWakeLock?.acquire() }
        } else {
            runCatching { if (chargingWakeLock?.isHeld == true) chargingWakeLock?.release() }
        }
    }

    private fun releaseHybridLocks() {
        powerReceiver?.let { runCatching { unregisterReceiver(it) } }
        powerReceiver = null
        runCatching { if (chargingWakeLock?.isHeld == true) chargingWakeLock?.release() }
        chargingWakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    // --- ServiceCallbacks ---

    override fun onStatusChanged(running: Boolean, connectedCount: Int) {
        if (!running) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIF_STATUS_ID, buildStatusNotification(connectedCount))
    }

    override fun onIncomingPairRequest(deviceId: String, deviceName: String, code: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val acceptIntent = PendingIntent.getService(
            this,
            deviceId.hashCode() * 3 + 1,
            Intent(this, KdeConnectService::class.java).setAction(ACTION_ACCEPT_PAIR).putExtra(EXTRA_DEVICE_ID, deviceId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val declineIntent = PendingIntent.getService(
            this,
            deviceId.hashCode() * 3 + 2,
            Intent(this, KdeConnectService::class.java).setAction(ACTION_DECLINE_PAIR).putExtra(EXTRA_DEVICE_ID, deviceId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, KdeConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (code.isNotBlank()) "$deviceName wants to pair ($code)" else "$deviceName wants to pair"
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("KDE Connect Pairing")
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .addAction(0, "Accept", acceptIntent)
            .addAction(0, "Decline", declineIntent)
            .build()
        runCatching { nm.notify(pairNotifId(deviceId), notif) }
    }

    override fun onClearPairRequest(deviceId: String) {
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(pairNotifId(deviceId)) }
    }

    override fun onRingRequested(deviceName: String) {
        mainHandler.post { startRingtone(deviceName) }
    }

    override fun onStopRingRequested() {
        mainHandler.post { stopRingtone() }
    }

    override fun onPingReceived(deviceName: String, message: String?) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            this,
            101,
            Intent(this, KdeConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Ping from $deviceName")
            .setContentText(message ?: "Ping!")
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        runCatching { nm.notify(NOTIF_PING_ID, notif) }
    }

    // --- Ringtone ---

    private fun startRingtone(deviceName: String) {
        stopRingtone()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        if (uri != null) {
            runCatching {
                ringPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    setDataSource(this@KdeConnectService, uri)
                    isLooping = true
                    prepare()
                    start()
                }
            }.onFailure { Log.w(TAG, "Ringtone playback failed: ${it.message}") }
        }
        mainHandler.removeCallbacks(autoStopRing)
        mainHandler.postDelayed(autoStopRing, 60_000L)

        val stopIntent = PendingIntent.getService(
            this,
            200,
            Intent(this, KdeConnectService::class.java).setAction(ACTION_STOP_RING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            201,
            Intent(this, KdeConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Find My Phone")
            .setContentText("Ringing requested by $deviceName")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
        runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIF_RING_ID, notif) }
    }

    private fun stopRingtone() {
        mainHandler.removeCallbacks(autoStopRing)
        ringPlayer?.let { mp ->
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.release() }
        }
        ringPlayer = null
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_RING_ID) }
    }

    // --- Foreground & Receivers ---

    private fun startAsForeground(running: Boolean, connectedCount: Int) {
        val notif = buildStatusNotification(if (running) connectedCount else 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_STATUS_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_STATUS_ID, notif)
        }
    }

    private fun buildStatusNotification(connectedCount: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, KdeConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, KdeConnectService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (connectedCount > 0) "$connectedCount connected" else "ready on port 1716"
        return NotificationCompat.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("KDE Connect")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_STATUS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_STATUS, "KDE Connect service", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ALERTS, "KDE Connect alerts", NotificationManager.IMPORTANCE_HIGH),
            )
        }
    }

    private fun registerReceivers() {
        runCatching {
            registerReceiver(
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                },
            )
        }
        runCatching {
            val cm = getSystemService(ClipboardManager::class.java)
            val listener = ClipboardManager.OnPrimaryClipChangedListener {
                KdeConnectManager.onLocalClipboardChanged(this)
            }
            clipboardListener = listener
            cm?.addPrimaryClipChangedListener(listener)
        }
        runCatching {
            val conn = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    mainHandler.postDelayed({ KdeConnectManager.scanNow() }, 800L)
                }
            }
            networkCallback = cb
            conn?.registerDefaultNetworkCallback(cb)
        }
    }

    private fun unregisterReceivers() {
        runCatching { unregisterReceiver(batteryReceiver) }
        clipboardListener?.let { listener ->
            runCatching { getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(listener) }
        }
        clipboardListener = null
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
    }

    private fun pairNotifId(deviceId: String): Int = 7200 + (deviceId.hashCode() and 0x0FFF)

    companion object {
        private const val TAG = "KdeConnectService"
        private const val CHANNEL_STATUS = "kdeconnect_status"
        private const val CHANNEL_ALERTS = "kdeconnect_alerts"
        private const val NOTIF_STATUS_ID = 7101
        private const val NOTIF_RING_ID = 7102
        private const val NOTIF_PING_ID = 7103

        const val ACTION_STOP = "com.metrowin.launcher.kdeconnect.STOP"
        const val ACTION_STOP_RING = "com.metrowin.launcher.kdeconnect.STOP_RING"
        const val ACTION_ACCEPT_PAIR = "com.metrowin.launcher.kdeconnect.ACCEPT_PAIR"
        const val ACTION_DECLINE_PAIR = "com.metrowin.launcher.kdeconnect.DECLINE_PAIR"
        const val ACTION_SCAN = "com.metrowin.launcher.kdeconnect.SCAN"
        const val EXTRA_DEVICE_ID = "device_id"

        fun start(context: Context) {
            val intent = Intent(context, KdeConnectService::class.java)
            runCatching {
                context.startForegroundService(intent)
            }.onFailure {
                Log.w(TAG, "Cannot startForegroundService: ${it.message}")
            }
        }

        fun stop(context: Context) {
            KdeConnectManager.detachAndStop()
            runCatching { context.stopService(Intent(context, KdeConnectService::class.java)) }
        }

        @Volatile
        private var demandWakeLock: android.os.PowerManager.WakeLock? = null

        /** Acquires a timed partial WakeLock (default 5 min) when woken on demand from a paired device. */
        fun boostPower(context: Context, durationMs: Long = 5 * 60_000L) {
            val pm = context.applicationContext.getSystemService(android.os.PowerManager::class.java) ?: return
            val wl = demandWakeLock ?: pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "WinLauncher:EcoWake").apply {
                setReferenceCounted(false)
                demandWakeLock = this
            }
            runCatching { wl.acquire(durationMs) }
        }

        internal fun isDeviceCharging(context: Context): Boolean {
            val bm = context.applicationContext.getSystemService(android.os.BatteryManager::class.java)
            return bm?.isCharging == true
        }
    }
}
