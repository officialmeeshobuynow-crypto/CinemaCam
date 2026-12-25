package com.cinemacam.app.telemetry

import android.content.Context
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThermalLevel(val label: String, val severity: Int) {
    NORMAL("OK", 0),
    LIGHT("Warm", 1),
    MODERATE("Hot", 2),
    SEVERE("Throttling", 3),
    CRITICAL("Critical", 4)
}

class ThermalMonitor(context: Context) {
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val _level = MutableStateFlow(readCurrentLevel())
    val level: StateFlow<ThermalLevel> = _level.asStateFlow()

    private var listener: PowerManager.OnThermalStatusChangedListener? = null

    fun start() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && listener == null) {
            val l = PowerManager.OnThermalStatusChangedListener { status ->
                _level.value = mapStatus(status)
            }
            listener = l
            runCatching { powerManager.addThermalStatusListener(l) }
        }
        _level.value = readCurrentLevel()
    }

    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            listener?.let { runCatching { powerManager.removeThermalStatusListener(it) } }
            listener = null
        }
    }

    private fun readCurrentLevel(): ThermalLevel {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalLevel.NORMAL
        return mapStatus(powerManager.currentThermalStatus)
    }

    private fun mapStatus(status: Int): ThermalLevel = when {
        status >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalLevel.CRITICAL
        status >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
        status >= PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
        status >= PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
        else -> ThermalLevel.NORMAL
    }
}
