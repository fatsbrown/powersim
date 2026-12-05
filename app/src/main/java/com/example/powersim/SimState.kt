package com.example.powersim

import android.os.Handler
import android.os.Looper
import kotlin.math.roundToInt

/**
 * State shared between the UI (MainActivity) and the foreground service (PowerService).
 * Both run in the same process, so a plain singleton is enough.
 */
object SimState {
    @Volatile var running = false
    @Volatile var status = "Stopped"

    // Parameters edited in the UI
    @Volatile var power = 200
    @Volatile var cadence = 90
    @Volatile var dynamic = false
    @Volatile var upGrade = "3"
    @Volatile var upPercent = "10"
    @Volatile var downGrade = "-3"
    @Volatile var downPercent = "20"
    @Volatile var upMultiplier = "1"
    @Volatile var downMultiplier = "2"

    // Values produced by the service
    @Volatile var grade = 0.0          // grade received from the client (%)
    @Volatile var adjustedGrade = 0.0  // grade after applying the multiplier (%)
    @Volatile var sentWatts = 0

    // UI callback, set only while the activity is in the foreground
    @Volatile var listener: (() -> Unit)? = null
    private val main = Handler(Looper.getMainLooper())

    fun notifyChanged() {
        main.post { listener?.invoke() }
    }

    private fun num(s: String, default: Double): Double =
        s.replace(',', '.').toDoubleOrNull() ?: default

    /** Received grade scaled by the uphill/downhill multiplier, to compensate for Zwift's grade scaling. */
    fun computeAdjustedGrade(): Double {
        val g = grade
        return if (g < 0) g * num(downMultiplier, 2.0) else g * num(upMultiplier, 1.0)
    }

    /** Applies the dynamic mode rules to the base power set with the slider. */
    fun computeEffectivePower(): Int {
        val base = power
        if (!dynamic) return base
        val g = computeAdjustedGrade()
        val factor = when {
            g >= num(upGrade, 3.0) -> 1.0 + num(upPercent, 10.0) / 100.0
            g <= num(downGrade, -3.0) -> 1.0 - num(downPercent, 20.0) / 100.0
            else -> 1.0
        }
        return (base * factor).roundToInt().coerceIn(0, 2000)
    }
}
