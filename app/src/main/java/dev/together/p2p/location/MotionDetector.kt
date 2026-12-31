package dev.together.p2p.location

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener

class MotionDetector(
    context: Context,
    private val onSignificantMotion: () -> Unit,
) {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sigSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    @Volatile private var active = false

    fun hasSignificantMotionSensor(): Boolean = sigSensor != null

    private val triggerListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            if (!active) return
            onSignificantMotion()
            arm()
        }
    }

    fun start() {
        active = true
        arm()
    }

    fun stop() {
        active = false
        val sm = sensorManager ?: return
        val s = sigSensor ?: return
        runCatching { sm.cancelTriggerSensor(triggerListener, s) }
    }

    private fun arm() {
        if (!active) return
        val sm = sensorManager ?: return
        val s = sigSensor ?: return
        runCatching { sm.requestTriggerSensor(triggerListener, s) }
    }
}
