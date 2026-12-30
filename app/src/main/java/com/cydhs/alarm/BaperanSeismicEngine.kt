package com.cydhs.alarm

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Mesin deteksi getaran mikro / gempa independen untuk CydhsAlarm.
 * - Band-pass DSP (0.4 - 10.6 Hz) membuang gravitasi & thermal noise.
 * - Auto failover: TYPE_LINEAR_ACCELERATION -> TYPE_ACCELEROMETER+HPF bila 1.5s tanpa event.
 * - Triple trigger: BURST (multi-hit), STA/LTA (gelombang gempa halus), IMPACT (hentakan besar).
 */
class BaperanSeismicEngine(
    context: Context,
    private val callback: Callback
) : SensorEventListener {

    interface Callback {
        fun onStatus(status: Status)
        fun onTrigger(event: TriggerEvent)
    }

    data class Status(
        val active: Boolean,
        val sensorName: String,
        val state: String,          // OFF | CALIBRATING | ARMED | MUTED
        val liveMag: Float,
        val peakMag: Float,
        val noiseFloor: Float,
        val effectiveThreshold: Float,
        val staLtaRatio: Float,
        val axisHint: String
    )

    data class TriggerEvent(
        val reason: String,         // BURST | STA_LTA | IMPACT | SIMULASI
        val peakMag: Float,
        val staLtaRatio: Float,
        val effectiveThreshold: Float,
        val axisHint: String,
        val sensorName: String
    )

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeSensor: Sensor? = null
    @Volatile private var isLinearSensor = false
    @Volatile private var sensorLabel = "NONE"
    @Volatile private var receivedAnyEvent = false
    @Volatile private var evCount = 0L
    @Volatile private var lastErr = ""
    @Volatile private var lastStatus = Status(false, "-", "OFF", 0f, 0f, 0f, 0.035f, 0f, "-")

    @Volatile var userThreshold: Float = 0.035f
    @Volatile var autoNoiseGate: Boolean = true
    @Volatile var requiredHits: Int = 2
    @Volatile var staLtaTrigger: Float = 2.8f
    @Volatile var cooldownMs: Long = 3000L
    @Volatile private var running: Boolean = false
    @Volatile private var muteUntilMs: Long = 0L

    @Volatile private var noiseFloor = 0.012f
    @Volatile private var noiseStd = 0.004f

    private var lastEventNs = 0L
    private var gravX = 0f
    private var gravY = 0f
    private var gravZ = 0f
    private var gravInit = false
    private var filtX = 0f
    private var filtY = 0f
    private var filtZ = 0f

    private var startElapsedMs = 0L
    private var calibrating = false
    private val calibSamples = ArrayList<Float>(160)

    private var sta = 0.012f
    private var lta = 0.012f
    private var staHoldMs = 0L

    private val hitTimes = ArrayDeque<Long>(16)
    private var peakMag = 0f
    private var lastTriggerMs = 0L
    private var lastUiPushMs = 0L

    private val failoverRunnable = Runnable {
        if (!running || !isLinearSensor || receivedAnyEvent) return@Runnable
        val raw = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return@Runnable
        try {
            sensorManager.unregisterListener(this)
            activeSensor = raw
            isLinearSensor = false
            sensorLabel = "ACCEL+HPF(FB)"
            android.util.Log.i("Baperan", "failover -> ACCEL+HPF(FB)")
            gravInit = false
            lastEventNs = 0L
            filtX = 0f; filtY = 0f; filtZ = 0f
            startCalibrationInternal()
            val h = sensorHandler ?: return@Runnable
            sensorManager.registerListener(this, raw, SensorManager.SENSOR_DELAY_GAME, 0, h)
            pushStatus("CALIBRATING", 0f, noiseFloor, computeEffectiveThreshold(), 1f, "-")
        } catch (_: Throwable) {}
    }

    fun hasAnySensor(): Boolean {
        return sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null ||
               sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
    }

    fun isRunning(): Boolean = running
    fun getSnapshot(): Status = lastStatus
    fun getEventCount(): Long = evCount
    fun getLastError(): String = lastErr

    fun start(resetCalibration: Boolean = true) {
        if (running) {
            if (resetCalibration) requestRecalibrate()
            return
        }

        val linear = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val raw = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val chosen = linear ?: raw
        if (chosen == null) {
            sensorLabel = "UNAVAILABLE"
            lastErr = "NO_SENSOR"
            android.util.Log.w("Baperan", "start() NO_SENSOR")
            pushStatus("OFF", 0f, 0f, computeEffectiveThreshold(), 0f, "-")
            return
        }

        activeSensor = chosen
        isLinearSensor = (linear != null)
        sensorLabel = if (isLinearSensor) "LINEAR_ACCEL" else "ACCEL+HPF"
        receivedAnyEvent = false
        evCount = 0L
        lastErr = ""

        running = true
        lastEventNs = 0L
        gravInit = false
        filtX = 0f; filtY = 0f; filtZ = 0f
        staHoldMs = 0L
        peakMag = 0f
        hitTimes.clear()
        if (resetCalibration) {
            startCalibrationInternal()
        } else {
            calibrating = false
        }

        val thread = HandlerThread("CydhsBaperanDSP").also { it.start() }
        val handler = Handler(thread.looper)
        sensorThread = thread
        sensorHandler = handler

        acquireWakeLock()

        val ok = try {
            sensorManager.registerListener(this, chosen, SensorManager.SENSOR_DELAY_GAME, 0, handler)
        } catch (_: Throwable) {
            false
        }
        if (!ok) {
            if (isLinearSensor && raw != null) {
                activeSensor = raw
                isLinearSensor = false
                sensorLabel = "ACCEL+HPF(FB)"
                val okFb = try {
                    sensorManager.registerListener(this, raw, SensorManager.SENSOR_DELAY_GAME, 0, handler)
                } catch (_: Throwable) {
                    false
                }
                if (!okFb) {
                    stop()
                    return
                }
            } else {
                stop()
                return
            }
        }

        android.util.Log.i("Baperan", "start() ok=$ok sensor=$sensorLabel")
        if (isLinearSensor) {
            handler.postDelayed(failoverRunnable, 1500L)
        }
        pushStatus(if (calibrating) "CALIBRATING" else "ARMED", 0f, noiseFloor, computeEffectiveThreshold(), 1f, "-")
    }

    fun stop() {
        running = false
        calibrating = false
        sensorHandler?.removeCallbacksAndMessages(null)
        try {
            sensorManager.unregisterListener(this)
        } catch (_: Throwable) {}
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        releaseWakeLock()
        pushStatus("OFF", 0f, noiseFloor, computeEffectiveThreshold(), 0f, "-")
    }

    fun requestRecalibrate() {
        sensorHandler?.post {
            if (running) startCalibrationInternal()
        }
    }

    fun resetPeak() {
        sensorHandler?.post { peakMag = 0f }
    }

    fun muteFor(durationMs: Long) {
        val target = SystemClock.elapsedRealtime() + durationMs
        if (target > muteUntilMs) muteUntilMs = target
        sensorHandler?.post {
            hitTimes.clear()
            staHoldMs = 0L
        }
    }

    fun simulateTrigger() {
        val thr = computeEffectiveThreshold()
        val ev = TriggerEvent(
            reason = "SIMULASI",
            peakMag = (thr * 2.2f).coerceAtLeast(0.08f),
            staLtaRatio = staLtaTrigger + 0.9f,
            effectiveThreshold = thr,
            axisHint = "SIM",
            sensorName = sensorLabel
        )
        mainHandler.post { callback.onTrigger(ev) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent?) {
        if (!running || event == null) return
        receivedAnyEvent = true
        evCount += 1L
        if (evCount == 1L) android.util.Log.i("Baperan", "first event from $sensorLabel")
        val nowMs = SystemClock.elapsedRealtime()

        val dt = if (lastEventNs == 0L) 0.02f
                 else ((event.timestamp - lastEventNs) / 1_000_000_000f).coerceIn(0.002f, 0.2f)
        lastEventNs = event.timestamp

        val rx = event.values[0]
        val ry = event.values[1]
        val rz = event.values[2]

        // 1) Gravity / drift removal
        if (!gravInit) {
            gravX = rx; gravY = ry; gravZ = rz
            gravInit = true
        }
        val rcHp = if (isLinearSensor) 1.50f else 0.40f
        val alphaHp = rcHp / (rcHp + dt)
        gravX = alphaHp * gravX + (1f - alphaHp) * rx
        gravY = alphaHp * gravY + (1f - alphaHp) * ry
        gravZ = alphaHp * gravZ + (1f - alphaHp) * rz

        val linX = rx - gravX
        val linY = ry - gravY
        val linZ = rz - gravZ

        // 2) Low-pass anti-hiss (>10.6 Hz) -> band-pass seismik 0.4 - 10.6 Hz
        val alphaLp = dt / (0.015f + dt)
        filtX += alphaLp * (linX - filtX)
        filtY += alphaLp * (linY - filtY)
        filtZ += alphaLp * (linZ - filtZ)

        val mag = sqrt(filtX * filtX + filtY * filtY + filtZ * filtZ)
        val horizMag = sqrt(filtX * filtX + filtY * filtY)
        val vertMag = abs(filtZ)
        val axisHint = when {
            horizMag > vertMag * 1.2f -> "XY (Goyang/S-Wave)"
            vertMag > horizMag * 1.2f -> "Z (Ketuk/P-Wave)"
            else -> "XYZ"
        }

        // 3) Kalibrasi otomatis 2.5s (buang 350ms awal bekas sentuh layar)
        if (calibrating) {
            val elapsed = nowMs - startElapsedMs
            if (elapsed >= 350L && calibSamples.size < 160) {
                calibSamples.add(mag)
            }
            if (elapsed >= 2500L) {
                finishCalibration()
            }
            if (nowMs - lastUiPushMs >= 100L) {
                lastUiPushMs = nowMs
                pushStatus("CALIBRATING", mag, noiseFloor, computeEffectiveThreshold(), 1f, axisHint)
            }
            return
        }

        // 4) Mute anti feedback-loop (speaker/vibrator)
        if (nowMs < muteUntilMs) {
            if (nowMs - lastUiPushMs >= 120L) {
                lastUiPushMs = nowMs
                pushStatus("MUTED", mag, noiseFloor, computeEffectiveThreshold(), sta / maxOf(lta, 0.006f), axisHint)
            }
            return
        }

        if (mag > peakMag) peakMag = mag
        val effThr = computeEffectiveThreshold()

        // 5) STA/LTA (0.3s vs 6.0s; freeze LTA saat ada anomali)
        val staAlpha = dt / (0.30f + dt)
        val ltaAlpha = dt / (6.0f + dt)
        sta += staAlpha * (mag - sta)
        val preRatio = sta / maxOf(lta, 0.006f)
        if (mag < effThr && preRatio < 2.0f) {
            lta += ltaAlpha * (mag - lta)
        }
        val ratio = sta / maxOf(lta, 0.006f)

        // 6) Triple Trigger
        while (hitTimes.isNotEmpty() && nowMs - hitTimes.peekFirst()!! > 500L) {
            hitTimes.pollFirst()
        }
        var reason: String? = null
        if (mag >= effThr * 2.5f && mag >= 0.06f) {
            reason = "IMPACT"
        } else if (mag >= effThr) {
            hitTimes.addLast(nowMs)
            if (hitTimes.size >= requiredHits.coerceIn(1, 5)) {
                reason = "BURST"
            }
        }
        if (reason == null) {
            val minWaveFloor = maxOf(noiseFloor * 1.9f, userThreshold * 0.65f)
            if (ratio >= staLtaTrigger && sta >= minWaveFloor) {
                staHoldMs += (dt * 1000f).toLong()
                if (staHoldMs >= 180L) reason = "STA_LTA"
            } else {
                staHoldMs = maxOf(0L, staHoldMs - (dt * 1000f).toLong())
            }
        }

        if (reason != null && nowMs - lastTriggerMs >= cooldownMs) {
            lastTriggerMs = nowMs
            hitTimes.clear()
            staHoldMs = 0L
            val ev = TriggerEvent(
                reason = reason,
                peakMag = maxOf(mag, sta),
                staLtaRatio = ratio,
                effectiveThreshold = effThr,
                axisHint = axisHint,
                sensorName = sensorLabel
            )
            mainHandler.post { callback.onTrigger(ev) }
        }

        if (nowMs - lastUiPushMs >= 100L) {
            lastUiPushMs = nowMs
            pushStatus("ARMED", mag, noiseFloor, effThr, ratio, axisHint)
        }
    }

    private fun startCalibrationInternal() {
        calibrating = true
        calibSamples.clear()
        startElapsedMs = SystemClock.elapsedRealtime()
        hitTimes.clear()
        staHoldMs = 0L
    }

    private fun finishCalibration() {
        calibrating = false
        if (calibSamples.size >= 10) {
            calibSamples.sort()
            val keep = (calibSamples.size * 0.90f).toInt().coerceAtLeast(5)
            var sum = 0.0
            for (i in 0 until keep) sum += calibSamples[i]
            val mean = (sum / keep).toFloat()
            var vSum = 0.0
            for (i in 0 until keep) {
                val d = calibSamples[i] - mean
                vSum += d * d
            }
            val std = sqrt(vSum / keep).toFloat()
            noiseFloor = mean.coerceIn(0.002f, 0.20f)
            noiseStd = std.coerceIn(0.001f, 0.12f)
        }
        sta = maxOf(noiseFloor, 0.006f)
        lta = sta
    }

    private fun computeEffectiveThreshold(): Float {
        val rawUser = userThreshold.coerceIn(0.015f, 1.0f)
        if (!autoNoiseGate) return rawUser
        val adaptive = (noiseFloor + 3.0f * noiseStd).coerceAtLeast(0.012f)
        return maxOf(rawUser, adaptive)
    }

    private fun pushStatus(state: String, live: Float, noise: Float, eff: Float, ratio: Float, axis: String) {
        val st = Status(running, sensorLabel, state, live, peakMag, noise, eff, ratio, axis)
        lastStatus = st
        mainHandler.post { callback.onStatus(st) }
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CydhsAlarm:BaperanDSP")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) wakeLock?.acquire()
        } catch (_: Throwable) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
    }
}
