package com.example.gps1

import android.content.Context
import android.content.SharedPreferences
import android.util.Log

class TrackingConfigManager(context: Context) {

    companion object {
        private const val TAG = "TrackingConfigManager"
        private const val PREFS_NAME = "tracking_config_prefs"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private var currentConfig: TrackingPresets.TrackingModeConfig = loadConfigFromPrefs()

    fun getConfig(): TrackingPresets.TrackingModeConfig = currentConfig

    // Aplica un preset predefinido (walking, cycling, driving, test)
    fun applyPreset(preset: TrackingPresets.TrackingModeConfig) {
        currentConfig = preset
        saveConfigToPrefs(currentConfig)
        Log.i(TAG, "Preset aplicado: $preset")
    }

    // Aplica parámetros personalizados de forma segura
    fun applyCustomSafe(
        minSpeedThreshold: Float? = null,
        accuracyThreshold: Float? = null,
        minUpdateInterval: Long? = null,
        minUpdateDistance: Float? = null,
        maxGpsJump: Double? = null
    ) {
        val old = currentConfig

        val safeConfig = TrackingPresets.TrackingModeConfig(
            minSpeedThreshold = minSpeedThreshold?.takeIf { it in 0f..50f } ?: old.minSpeedThreshold,
            accuracyThreshold = accuracyThreshold?.takeIf { it in 5f..100f } ?: old.accuracyThreshold,
            minUpdateInterval = minUpdateInterval?.takeIf { it >= 500L } ?: old.minUpdateInterval,
            minUpdateDistance = minUpdateDistance?.takeIf { it >= 1f } ?: old.minUpdateDistance,
            maxGpsJump = maxGpsJump?.takeIf { it in 10.0..5000.0 } ?: old.maxGpsJump
        )

        currentConfig = safeConfig
        saveConfigToPrefs(currentConfig)
        Log.i(TAG, "Parámetros personalizados seguros aplicados: $currentConfig")
    }

    private fun saveConfigToPrefs(config: TrackingPresets.TrackingModeConfig) {
        prefs.edit().apply {
            putFloat("minSpeedThreshold", config.minSpeedThreshold)
            putFloat("accuracyThreshold", config.accuracyThreshold)
            putLong("minUpdateInterval", config.minUpdateInterval)
            putFloat("minUpdateDistance", config.minUpdateDistance)
            putString("maxGpsJump", config.maxGpsJump.toString()) // Mantener precisión de Double
        }.apply()
        Log.d(TAG, "Configuración guardada en SharedPreferences")
    }

    private fun loadConfigFromPrefs(): TrackingPresets.TrackingModeConfig {
        return TrackingPresets.TrackingModeConfig(
            minSpeedThreshold = prefs.getFloat("minSpeedThreshold", TrackingPresets.WALKING.minSpeedThreshold),
            accuracyThreshold = prefs.getFloat("accuracyThreshold", TrackingPresets.WALKING.accuracyThreshold),
            minUpdateInterval = prefs.getLong("minUpdateInterval", TrackingPresets.WALKING.minUpdateInterval),
            minUpdateDistance = prefs.getFloat("minUpdateDistance", TrackingPresets.WALKING.minUpdateDistance),
            maxGpsJump = prefs.getString("maxGpsJump", TrackingPresets.WALKING.maxGpsJump.toString())?.toDouble()
                ?: TrackingPresets.WALKING.maxGpsJump
        )
    }
}
