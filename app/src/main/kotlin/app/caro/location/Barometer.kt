package app.caro.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * The phone's air-pressure sensor, if it has one. Height changes of half a metre show up, so CARO can tell when
 * the car went up a flyover (5-8 m) or down into an underpass, without any map data. Uses very little battery.
 */
class Barometer(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_PRESSURE)
    val available get() = sensor != null
    @Volatile private var hpa = -1.0
    @Volatile private var lastMs = 0L

    fun start() { sensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) } }
    fun stop() { runCatching { sm.unregisterListener(this) }; hpa = -1.0 }

    /** Height in metres relative to standard pressure (only differences matter), or null without a fresh reading. */
    fun heightM(): Double? {
        if (hpa <= 0 || System.currentTimeMillis() - lastMs > 5000) return null
        return SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, hpa.toFloat()).toDouble()
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values.firstOrNull()?.toDouble() ?: return
        hpa = if (hpa <= 0) v else hpa + (v - hpa) * 0.25   // light smoothing; a flyover climb takes several seconds
        lastMs = System.currentTimeMillis()
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}
