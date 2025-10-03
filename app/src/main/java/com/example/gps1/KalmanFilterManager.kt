package com.example.gps1

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorManager
import android.location.Location
import android.util.Log
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max

object KalmanFilterManager {

    private const val TAG = "KalmanFilterManager"
    private const val DEFAULT_PROCESS_NOISE = 1.0f
    private var currentMeasurementNoise = 10.0f

    private val lastFilteredLocation = AtomicReference<Location?>(null)
    private var lastTimestamp: Long = 0

    private var pLat = 1.0f
    private var pLon = 1.0f
    private var pAlt = 1.0f
    private var pSpeed = 1.0f

    // Fusión de sensores
    private val accel = FloatArray(3) { 0f }
    private val gyro = FloatArray(3) { 0f }
    private val magnet = FloatArray(3) { 0f }
    private val rotationMatrix = FloatArray(9) { 0f }
    private val orientationAngles = FloatArray(3) { 0f }
    private var isSensorsInitialized = false

    /**
     * Procesa los datos del sensor para actualizar el estado interno.
     */
    fun onSensorEvent(event: SensorEvent) {
        try {
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    System.arraycopy(event.values, 0, accel, 0, 3)
                    isSensorsInitialized = true
                }
                Sensor.TYPE_GYROSCOPE -> {
                    System.arraycopy(event.values, 0, gyro, 0, 3)
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    System.arraycopy(event.values, 0, magnet, 0, 3)
                }
            }

            if (isSensorsInitialized && accel[0] != 0f && magnet[0] != 0f) {
                if (SensorManager.getRotationMatrix(rotationMatrix, null, accel, magnet)) {
                    SensorManager.getOrientation(rotationMatrix, orientationAngles)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error en el procesamiento del sensor: ${e.message}")
        }
    }

    /**
     * Aplica el filtro de Kalman a una nueva ubicación.
     * Si ocurre un error, devuelve la ubicación original sin filtrar.
     */
    fun aplicarFiltroSeguro(nuevaLoc: Location, anterior: Location?): Location {
        return try {
            applyFilter(nuevaLoc, anterior)
        } catch (e: Exception) {
            Log.e(TAG, "Error en el filtro de Kalman: ${e.message}")
            nuevaLoc // Fallback a ubicación sin filtrar
        }
    }

    /**
     * Lógica principal del filtro de Kalman.
     */
    private fun applyFilter(newLoc: Location, previous: Location?): Location {
        val currentTime = System.currentTimeMillis()
        val filtered = Location(newLoc)
        val last = lastFilteredLocation.get()

        // Ajustar el ruido de medición según la precisión reportada
        currentMeasurementNoise = when {
            newLoc.accuracy > 30 -> 25.0f
            newLoc.accuracy > 15 -> 15.0f
            else -> 8.0f
        }

        if (last != null && previous != null) {
            val dt = max((currentTime - lastTimestamp) / 1000f, 0.001f)

            // Aplicar filtro a cada parámetro individualmente
            filtered.latitude = applyKalman(last.latitude, newLoc.latitude, pLat) { pLat = it }
            filtered.longitude = applyKalman(last.longitude, newLoc.longitude, pLon) { pLon = it }
            filtered.altitude = applyKalman(last.altitude, newLoc.altitude, pAlt) { pAlt = it }

            // Lógica para filtrar la velocidad
            if (newLoc.hasSpeed() && last.hasSpeed() && newLoc.speed < 50) {
                filtered.speed = applyKalman(last.speed, newLoc.speed, pSpeed) { pSpeed = it }
            } else if (newLoc.hasSpeed()) {
                filtered.speed = 0f
            }

            // Lógica para filtrar el rumbo (bearing)
            if (newLoc.hasBearing() && last.hasBearing()) {
                val lastB = last.bearing
                val newB = newLoc.bearing
                val diff = ((newB - lastB + 180) % 360) - 180
                filtered.bearing = (lastB + diff * 0.1f + 360) % 360
            }
        } else {
            // Reiniciar la covarianza del error en el primer punto
            pLat = 1f
            pLon = 1f
            pAlt = 1f
            pSpeed = 1f
        }

        filtered.accuracy = newLoc.accuracy
        lastFilteredLocation.set(filtered)
        lastTimestamp = currentTime
        return filtered
    }

    /**
     * Aplica el algoritmo de Kalman unidimensional para un solo valor.
     */
    private fun applyKalman(prev: Double, measured: Double, p: Float, updateP: (Float) -> Unit): Double {
        val pPredict = p + DEFAULT_PROCESS_NOISE
        val k = pPredict / (pPredict + currentMeasurementNoise)
        updateP((1 - k) * pPredict)
        return prev + k * (measured - prev)
    }

    private fun applyKalman(prev: Float, measured: Float, p: Float, updateP: (Float) -> Unit): Float {
        return applyKalman(prev.toDouble(), measured.toDouble(), p, updateP).toFloat()
    }

    /**
     * Reinicia el estado del filtro.
     */
    fun reset() {
        lastFilteredLocation.set(null)
        lastTimestamp = 0
        pLat = 1f
        pLon = 1f
        pAlt = 1f
        pSpeed = 1f
        currentMeasurementNoise = 10.0f
        accel.fill(0f)
        gyro.fill(0f)
        magnet.fill(0f)
        rotationMatrix.fill(0f)
        orientationAngles.fill(0f)
        isSensorsInitialized = false
    }

    fun getOrientation(): FloatArray = orientationAngles.copyOf()

    fun getFilterState(): String {
        return "Noise: $currentMeasurementNoise, Covariance: (lat=$pLat, lon=$pLon, alt=$pAlt, speed=$pSpeed)"
    }
}
