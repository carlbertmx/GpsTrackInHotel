package com.example.gps1

object TrackingPresets {
    data class TrackingModeConfig(
        val minSpeedThreshold: Float,
        val accuracyThreshold: Float,
        val minUpdateInterval: Long,
        val minUpdateDistance: Float,
        val maxGpsJump: Double
    )

    val WALKING = TrackingModeConfig(1.5f, 20f, 2000L, 3f, 200.0)
    val CYCLING = TrackingModeConfig(5f, 30f, 3000L, 5f, 500.0)
    val DRIVING = TrackingModeConfig(10f, 50f, 5000L, 10f, 1000.0)
    val TEST = TrackingModeConfig(1.5f, 20f, 1000L, 10f, 200.0)
}