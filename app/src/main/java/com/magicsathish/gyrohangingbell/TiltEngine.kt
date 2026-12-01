package com.magicsathish.gyrohangingbell

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import org.json.JSONObject
import java.util.Locale
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt
import kotlin.math.tanh

class TiltEngine(
    context: Context,
    private val minIntervalMs: Long = 16L,
    private val onTilt: (tiltY: Float, tiltX: Float, engine: TiltEngine) -> Unit
) : SensorEventListener {

    companion object {
        private const val TAG = "TiltEngine"
        const val MAX_Y = 0.55f
        const val MAX_X = 0.45f
        private const val GAIN_Y = 1.5f
        private const val GAIN_X = 1.5f
        private const val TAU_S = 0.045f
        private const val WARMUP_MS = 160L
        private const val WATCHDOG_MS = 1500L

        private val CHAIN = intArrayOf(
            Sensor.TYPE_GAME_ROTATION_VECTOR,
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_GRAVITY,
            Sensor.TYPE_ACCELEROMETER
        )

        fun typeName(type: Int): String = when (type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> "GAME_ROTATION"
            Sensor.TYPE_ROTATION_VECTOR -> "ROTATION"
            Sensor.TYPE_GRAVITY -> "GRAVITY"
            Sensor.TYPE_ACCELEROMETER -> "ACCEL"
            else -> "TYPE_$type"
        }

        private fun f4(v: Float): String = String.format(Locale.US, "%.4f", v)
    }

    private val appCtx = context.applicationContext
    private val sm = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val handler = Handler(Looper.getMainLooper())

    @Volatile var isRunning = false; private set
    @Volatile var sensorLabel = "none"; private set
    @Volatile var totalEvents = 0L; private set

    private var chainIndex = -1
    private var active: Sensor? = null
    private var sensorEvents = 0L
    private var startedAtMs = 0L
    private var lastEventNs = 0L
    private var lastEmitMs = 0L

    private var baselineReady = false
    private val nb = FloatArray(3)
    private val ub = FloatArray(3)
    private val upS = FloatArray(3)
    private var upInit = false

    private var lpY = 0f
    private var lpX = 0f
    private val rot = FloatArray(9)
    private val q = FloatArray(4)

    private var rotCacheMs = 0L
    private var rotCache = Surface.ROTATION_0

    private val watchdog = Runnable {
        if (isRunning && sensorEvents == 0L) {
            Log.w(TAG, "Watchdog: no events from $sensorLabel -> next sensor")
            tryNextSensor()
        }
    }

    fun start() {
        if (isRunning || sm == null) return
        isRunning = true
        totalEvents = 0L
        chainIndex = -1
        tryNextSensor()
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        handler.removeCallbacks(watchdog)
        try { sm?.unregisterListener(this) } catch (_: Throwable) {}
        active = null
        lpY = 0f; lpX = 0f
        sensorLabel = "none"
    }

    fun recenter() {
        baselineReady = false
        upInit = false
        startedAtMs = SystemClock.elapsedRealtime()
        lpY = 0f; lpX = 0f
    }

    fun jsArgs(ty: Float, tx: Float): String =
        "${f4(ty)},${f4(tx)},${JSONObject.quote(sensorLabel)},$totalEvents"

    private fun tryNextSensor() {
        val mgr = sm ?: return
        handler.removeCallbacks(watchdog)
        try { mgr.unregisterListener(this) } catch (_: Throwable) {}
        active = null
        while (++chainIndex < CHAIN.size) {
            val type = CHAIN[chainIndex]
            val s = mgr.getDefaultSensor(type) ?: continue
            val ok = mgr.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME, handler)
            if (!ok) continue
            active = s
            sensorLabel = typeName(type)
            sensorEvents = 0L
            baselineReady = false
            upInit = false
            lpY = 0f; lpX = 0f
            startedAtMs = SystemClock.elapsedRealtime()
            lastEventNs = 0L
            handler.postDelayed(watchdog, WATCHDOG_MS)
            return
        }
        sensorLabel = "none"
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int {
        val now = SystemClock.elapsedRealtime()
        if (now - rotCacheMs < 400L) return rotCache
        rotCacheMs = now
        rotCache = try {
            (appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
        } catch (_: Throwable) {
            Surface.ROTATION_0
        }
        return rotCache
    }

    private fun soft(x: Float, max: Float, gain: Float): Float = max * tanh(gain * x / max)
    private fun signedDen(x: Float): Float = if (x >= 0f) max(0.35f, x) else -max(0.35f, -x)

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !isRunning) return
        val sensor = event.sensor ?: return
        if (sensor.type != active?.type) return
        val type = sensor.type
        val v = event.values
        if (v.size < 3) return

        sensorEvents++
        totalEvents++

        val elapsedMs = SystemClock.elapsedRealtime() - startedAtMs
        val dt = if (lastEventNs == 0L) 0.02f
        else ((event.timestamp - lastEventNs) / 1.0e9f).coerceIn(0.001f, 0.1f)
        lastEventNs = event.timestamp
        val alpha = 1f - exp(-dt / TAU_S)
        val rotation = displayRotation()

        var yawS = 0f
        var pitchS = 0f

        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR || type == Sensor.TYPE_ROTATION_VECTOR) {
            if (v.size > 4) {
                q[0] = v[0]; q[1] = v[1]; q[2] = v[2]; q[3] = v[3]
                SensorManager.getRotationMatrixFromVector(rot, q)
            } else {
                SensorManager.getRotationMatrixFromVector(rot, v)
            }
            val dxX = rot[0]; val dxY = rot[3]; val dxZ = rot[6]
            val dyX = rot[1]; val dyY = rot[4]; val dyZ = rot[7]
            val dzX = rot[2]; val dzY = rot[5]; val dzZ = rot[8]
            val sx: FloatArray
            val sy: FloatArray
            when (rotation) {
                Surface.ROTATION_90 -> { sx = floatArrayOf(dyX, dyY, dyZ); sy = floatArrayOf(-dxX, -dxY, -dxZ) }
                Surface.ROTATION_180 -> { sx = floatArrayOf(-dxX, -dxY, -dxZ); sy = floatArrayOf(-dyX, -dyY, -dyZ) }
                Surface.ROTATION_270 -> { sx = floatArrayOf(-dyX, -dyY, -dyZ); sy = floatArrayOf(dxX, dxY, dxZ) }
                else -> { sx = floatArrayOf(dxX, dxY, dxZ); sy = floatArrayOf(dyX, dyY, dyZ) }
            }
            if (!baselineReady) {
                if (elapsedMs >= WARMUP_MS) {
                    nb[0] = dzX; nb[1] = dzY; nb[2] = dzZ
                    baselineReady = true
                }
            } else {
                yawS = nb[0] * sx[0] + nb[1] * sx[1] + nb[2] * sx[2]
                pitchS = nb[0] * sy[0] + nb[1] * sy[1] + nb[2] * sy[2]
            }
        } else {
            val n = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
            if (n < 1e-3f) return
            val ux = v[0] / n; val uy = v[1] / n; val uz = v[2] / n
            val sx: Float; val sy: Float
            when (rotation) {
                Surface.ROTATION_90 -> { sx = uy; sy = -ux }
                Surface.ROTATION_180 -> { sx = -ux; sy = -uy }
                Surface.ROTATION_270 -> { sx = -uy; sy = ux }
                else -> { sx = ux; sy = uy }
            }
            if (!upInit) {
                upS[0] = sx; upS[1] = sy; upS[2] = uz; upInit = true
            } else {
                upS[0] += (sx - upS[0]) * alpha
                upS[1] += (sy - upS[1]) * alpha
                upS[2] += (uz - upS[2]) * alpha
            }
            if (!baselineReady) {
                if (elapsedMs >= WARMUP_MS) {
                    ub[0] = upS[0]; ub[1] = upS[1]; ub[2] = upS[2]
                    baselineReady = true
                }
            } else {
                yawS = (upS[0] - ub[0]) / signedDen(ub[2])
                pitchS = -(upS[2] - ub[2]) / signedDen(ub[1])
            }
        }

        val rawY = soft(yawS, MAX_Y, GAIN_Y)
        val rawX = soft(-pitchS, MAX_X, GAIN_X)
        if (type == Sensor.TYPE_GAME_ROTATION_VECTOR || type == Sensor.TYPE_ROTATION_VECTOR) {
            lpY += (rawY - lpY) * alpha
            lpX += (rawX - lpX) * alpha
        } else {
            lpY = rawY; lpX = rawX
        }

        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastEmitMs < minIntervalMs) return
        lastEmitMs = nowMs
        onTilt(lpY, lpX, this)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
