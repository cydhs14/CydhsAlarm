package com.cydhs.alarm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

class AlarmGuardService : Service() {

    companion object {
        private const val TAG = "AlarmGuardService"
        const val CHANNEL_ID = "cydhs_alarm_guard"
        const val NOTIF_ID = 18765

        const val ACTION_START = "com.cydhs.alarm.ACTION_START"
        const val ACTION_UPDATE = "com.cydhs.alarm.ACTION_UPDATE"
        const val ACTION_STOP = "com.cydhs.alarm.ACTION_STOP"
        const val ACTION_TORCH = "com.cydhs.alarm.ACTION_TORCH"
        const val ACTION_VIBRATE = "com.cydhs.alarm.ACTION_VIBRATE"
        const val ACTION_STOP_MUSIC_NOTIF = "com.cydhs.alarm.ACTION_STOP_MUSIC_NOTIF"

        const val EXTRA_TITLE = "title"
        const val EXTRA_SUBTITLE = "subtitle"
        const val EXTRA_ENABLED = "enabled"

        @Volatile
        var onStopMusicRequested: (() -> Unit)? = null

        @Volatile
        var isRunning: Boolean = false
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var torchEnabled = false
    private var torchState = false
    private var cameraIdWithFlash: String? = null
    private var cameraManager: CameraManager? = null
    private var vibrator: Vibrator? = null
    private var lastTitle = "CydhsAlarm Guard Aktif"
    private var lastSubtitle = "Menjaga sensor & pemutar musik lokal"

    private val torchRunnable = object : Runnable {
        override fun run() {
            if (!torchEnabled) {
                setTorchSafe(false)
                return
            }
            torchState = !torchState
            setTorchSafe(torchState)
            mainHandler.postDelayed(this, 180L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        cameraIdWithFlash = findFlashCameraId()
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFx()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                isRunning = false
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_MUSIC_NOTIF -> {
                // Only pauses music player; NEVER bypasses PIN disarm when alarm is triggered
                onStopMusicRequested?.invoke()
                return START_STICKY
            }
            ACTION_TORCH -> {
                val enable = intent.getBooleanExtra(EXTRA_ENABLED, false)
                setTorchStrobe(enable)
            }
            ACTION_VIBRATE -> {
                val enable = intent.getBooleanExtra(EXTRA_ENABLED, false)
                setVibration(enable)
            }
            ACTION_UPDATE -> {
                lastTitle = intent.getStringExtra(EXTRA_TITLE) ?: lastTitle
                lastSubtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: lastSubtitle
                updateNotification()
            }
            ACTION_START, null -> {
                isRunning = true
                lastTitle = intent?.getStringExtra(EXTRA_TITLE) ?: lastTitle
                lastSubtitle = intent?.getStringExtra(EXTRA_SUBTITLE) ?: lastSubtitle
                acquireWakeLock()
                startAsForeground()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopFx()
        releaseWakeLock()
        isRunning = false
        super.onDestroy()
    }

    private fun startAsForeground() {
        val notif = buildNotification(lastTitle, lastSubtitle)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.notify(NOTIF_ID, buildNotification(lastTitle, lastSubtitle))
    }

    private fun buildNotification(title: String, subtitle: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopMusicIntent = Intent(this, AlarmGuardService::class.java).apply {
            action = ACTION_STOP_MUSIC_NOTIF
        }
        val stopMusicPending = PendingIntent.getService(
            this,
            1,
            stopMusicIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_alarm)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_alarm),
                    getString(R.string.notif_action_stop_music),
                    stopMusicPending
                ).build()
            )

        return builder.build()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CydhsAlarm::GuardWakeLock").apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L) // 6 hours max guard window
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun findFlashCameraId(): String? {
        return try {
            val cm = cameraManager ?: return null
            cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Flash lookup failed: ${e.message}")
            null
        }
    }

    private fun setTorchStrobe(enable: Boolean) {
        mainHandler.removeCallbacks(torchRunnable)
        torchEnabled = enable
        torchState = false
        if (enable) {
            mainHandler.post(torchRunnable)
        } else {
            setTorchSafe(false)
        }
    }

    private fun setTorchSafe(on: Boolean) {
        val id = cameraIdWithFlash ?: return
        try {
            cameraManager?.setTorchMode(id, on)
        } catch (e: Exception) {
            Log.w(TAG, "setTorchMode($on) failed: ${e.message}")
        }
    }

    private fun setVibration(enable: Boolean) {
        val vib = vibrator ?: return
        try {
            if (enable && vib.hasVibrator()) {
                val timings = longArrayOf(0, 350, 180, 500, 220)
                val amplitudes = intArrayOf(0, 255, 0, 255, 0)
                vib.vibrate(VibrationEffect.createWaveform(timings, amplitudes, 0))
            } else {
                vib.cancel()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Vibration error: ${e.message}")
        }
    }

    private fun stopFx() {
        setTorchStrobe(false)
        setVibration(false)
    }
}
