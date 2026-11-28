package com.vessel.voyageeta

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class SpeedMonitorService : Service(), LocationListener, TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "com.vessel.voyageeta.ACTION_START_MONITOR"
        const val ACTION_STOP = "com.vessel.voyageeta.ACTION_STOP_MONITOR"
        const val ACTION_UPDATE_LIMIT = "com.vessel.voyageeta.ACTION_UPDATE_LIMIT"
        const val ACTION_TEST_ALERT = "com.vessel.voyageeta.ACTION_TEST_ALERT"

        const val EXTRA_LIMIT_KNOTS = "extra_limit_knots"
        const val EXTRA_ZONE_NAME = "extra_zone_name"

        const val BROADCAST_SOG_UPDATE = "com.vessel.voyageeta.SOG_UPDATE"
        const val EXTRA_LAT = "lat"
        const val EXTRA_LON = "lon"
        const val EXTRA_SOG = "sog"
        const val EXTRA_COG = "cog"
        const val EXTRA_ACCURACY = "accuracy"
        const val EXTRA_IS_OVER = "is_over"
        const val EXTRA_OVER_COUNT = "over_count"
        const val EXTRA_RUNNING = "running"

        private const val CHANNEL_MONITOR = "voyage_sog_monitor_v1"
        private const val CHANNEL_ALERT = "voyage_sog_alert_v1"
        private const val NOTIF_ID_MONITOR = 1001
        private const val NOTIF_ID_ALERT = 1002

        private const val MS_TO_KNOTS = 1.9438444924406
        private const val ALERT_COOLDOWN_MS = 25_000L
        private const val CONSECUTIVE_REQUIRED = 2

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentLimitKnots: Double = 9.8
            private set

        @Volatile
        var currentZoneName: String = "경주해협"
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var tts: TextToSpeech? = null
    private val ttsReady = AtomicBoolean(false)
    private var pendingSpeakText: String? = null

    private var consecutiveOverCount = 0
    private var lastAlertTimeMs = 0L
    private var lastSogKnots = 0.0
    private var lastLat = 0.0
    private var lastLon = 0.0
    private var lastCog = 0.0
    private var lastAccuracy = 0f

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            tts = TextToSpeech(applicationContext, this)
        } catch (_: Exception) {
            ttsReady.set(false)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            try {
                val res = tts?.setLanguage(Locale.KOREAN)
                if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setSpeechRate(1.02f)
                    tts?.setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    ttsReady.set(true)
                    val pending = pendingSpeakText
                    if (pending != null) {
                        pendingSpeakText = null
                        tts?.speak(pending, TextToSpeech.QUEUE_FLUSH, null, "sog_pending_${System.currentTimeMillis()}")
                    }
                }
            } catch (_: Exception) {
                ttsReady.set(false)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMonitoring()
                return START_NOT_STICKY
            }
            ACTION_TEST_ALERT -> {
                val limit = intent.getDoubleExtra(EXTRA_LIMIT_KNOTS, currentLimitKnots)
                val zone = intent.getStringExtra(EXTRA_ZONE_NAME) ?: currentZoneName
                triggerOverspeedAlarm(limit + 0.4, limit, zone, isTest = true)
                if (!isRunning) {
                    // Wait for TTS playback to finish before stopping ephemeral service
                    handler.postDelayed({
                        if (!isRunning) stopSelf()
                    }, 5500L)
                }
                return START_NOT_STICKY
            }
            ACTION_UPDATE_LIMIT -> {
                currentLimitKnots = intent.getDoubleExtra(EXTRA_LIMIT_KNOTS, currentLimitKnots)
                currentZoneName = intent.getStringExtra(EXTRA_ZONE_NAME) ?: currentZoneName
                consecutiveOverCount = 0
                if (isRunning) {
                    updateMonitorNotification(lastSogKnots, false)
                    broadcastState(false)
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                if (intent != null) {
                    currentLimitKnots = intent.getDoubleExtra(EXTRA_LIMIT_KNOTS, currentLimitKnots)
                    currentZoneName = intent.getStringExtra(EXTRA_ZONE_NAME) ?: currentZoneName
                }
                if (!hasLocationPermission()) {
                    isRunning = false
                    broadcastState(false)
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundMonitor()
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun startForegroundMonitor() {
        consecutiveOverCount = 0
        isRunning = true

        val notif = buildMonitorNotification(
            "GPS 위성 수신 대기 중 · 제한 %.1f kts (%s)".format(Locale.US, currentLimitKnots, currentZoneName)
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID_MONITOR, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_ID_MONITOR, notif)
            }
        } catch (_: SecurityException) {
            isRunning = false
            broadcastState(false)
            stopSelf()
            return
        }

        try {
            locationManager?.removeUpdates(this)
            val providers = locationManager?.getProviders(true) ?: emptyList()
            if (providers.contains(LocationManager.GPS_PROVIDER)) {
                locationManager?.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    3000L,
                    0f,
                    this
                )
            } else if (providers.contains(LocationManager.NETWORK_PROVIDER)) {
                locationManager?.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    5000L,
                    0f,
                    this
                )
            }
        } catch (_: SecurityException) {
            stopMonitoring()
            return
        }

        broadcastState(false)
    }

    private fun stopMonitoring() {
        isRunning = false
        consecutiveOverCount = 0
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {}
        broadcastState(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    override fun onLocationChanged(location: Location) {
        lastLat = location.latitude
        lastLon = location.longitude
        lastAccuracy = location.accuracy
        if (location.hasBearing()) {
            lastCog = location.bearing.toDouble()
        }

        val sogKnots = if (location.hasSpeed()) {
            location.speed.toDouble() * MS_TO_KNOTS
        } else {
            0.0
        }
        lastSogKnots = sogKnots

        val isAccurate = !location.hasAccuracy() || location.accuracy <= 80f
        if (isAccurate && sogKnots > currentLimitKnots) {
            consecutiveOverCount++
        } else {
            consecutiveOverCount = 0
        }

        val isOverAlarm = consecutiveOverCount >= CONSECUTIVE_REQUIRED
        updateMonitorNotification(sogKnots, isOverAlarm)
        broadcastState(isOverAlarm)

        if (isOverAlarm) {
            val now = System.currentTimeMillis()
            if (now - lastAlertTimeMs >= ALERT_COOLDOWN_MS) {
                lastAlertTimeMs = now
                triggerOverspeedAlarm(sogKnots, currentLimitKnots, currentZoneName, isTest = false)
            }
        }
    }

    @Deprecated("Deprecated in Android API 29")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun updateMonitorNotification(sogKnots: Double, isOver: Boolean) {
        val statusPrefix = if (isOver) "⚠ 초과! " else ""
        val text = "%s현재 SOG %.1f kts / 제한 %.1f kts (%s) · 오프라인 GPS".format(
            Locale.US, statusPrefix, sogKnots, currentLimitKnots, currentZoneName
        )
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_MONITOR, buildMonitorNotification(text))
    }

    private fun buildMonitorNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, SpeedMonitorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_stat_ship)
            .setContentTitle("Voyage ETA · 제한속력 감시 중")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(openPending)
            .addAction(0, "감시 종료", stopPending)
            .build()
    }

    private fun triggerOverspeedAlarm(sog: Double, limit: Double, zone: String, isTest: Boolean) {
        val title = if (isTest) "⚠ [테스트] 제한속력 초과 경보" else "⚠ 제한속력 초과 ($zone)"
        val body = "현재 SOG %.1f kts (제한 %.1f kts 초과) — 즉시 RPM 감속 확인!".format(Locale.US, sog, limit)

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 2, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alertNotif = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_stat_ship)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_ALERT, alertNotif)

        // Vibrate pattern
        try {
            val pattern = longArrayOf(0, 350, 150, 350, 150, 500)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createWaveform(pattern, -1))
            }
        } catch (_: Exception) {}

        // Alarm beep with guaranteed native release
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 450)
            handler.postDelayed({
                try { tg.release() } catch (_: Exception) {}
            }, 650L)
        } catch (_: Exception) {}

        // Korean TTS voice warning
        val msg = if (isTest) {
            "제한속력 초과 경보 테스트입니다. %s 제한 %.1f 노트 초과, 현재 %.1f 노트입니다.".format(Locale.US, zone, limit, sog)
        } else {
            "주의. %s 제한속력 초과. 현재 대지속력 %.1f 노트입니다. 감속하세요.".format(Locale.US, zone, sog)
        }

        if (ttsReady.get()) {
            try {
                tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "sog_alert_${System.currentTimeMillis()}")
            } catch (_: Exception) {}
        } else {
            pendingSpeakText = msg
        }
    }

    private fun broadcastState(isOver: Boolean) {
        val intent = Intent(BROADCAST_SOG_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, isRunning)
            putExtra(EXTRA_LAT, lastLat)
            putExtra(EXTRA_LON, lastLon)
            putExtra(EXTRA_SOG, lastSogKnots)
            putExtra(EXTRA_COG, lastCog)
            putExtra(EXTRA_ACCURACY, lastAccuracy)
            putExtra(EXTRA_IS_OVER, isOver)
            putExtra(EXTRA_OVER_COUNT, consecutiveOverCount)
            putExtra(EXTRA_LIMIT_KNOTS, currentLimitKnots)
            putExtra(EXTRA_ZONE_NAME, currentZoneName)
        }
        sendBroadcast(intent)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val monitorChannel = NotificationChannel(
            CHANNEL_MONITOR,
            "제한속력 백그라운드 감시",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "경주해협·인천 VSR·입출항 제한구역 오프라인 GPS 감시 상태 표시"
            setShowBadge(false)
        }
        nm.createNotificationChannel(monitorChannel)

        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val alertChannel = NotificationChannel(
            CHANNEL_ALERT,
            "제한속력 초과 긴급 경보",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "대지속력(SOG) 제한 초과 시 상단 팝업 및 경보음"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 350, 150, 350, 150, 500)
            setSound(
                alarmSound,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(alertChannel)
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        try {
            locationManager?.removeUpdates(this)
        } catch (_: Exception) {}
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
