package com.example.gps1

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

class TrackingService : Service() {

    companion object {
        private const val TAG = "TrackingService"
        private const val CHANNEL_ID = "gps_tracking_channel"
        private const val NOTIFICATION_ID = 1

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
    }

    private val binder = LocalBinder()
    @Volatile
    private var isServiceRunning = false

    inner class LocalBinder : Binder() {
        fun getService(): TrackingService = this@TrackingService
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service onCreate")
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            when (intent?.action) {
                ACTION_START -> {
                    if (iniciarServicioForeground()) {
                        START_STICKY
                    } else {
                        STOP_FOREGROUND_REMOVE
                    }
                }
                ACTION_STOP -> {
                    detenerServicio()
                    STOP_FOREGROUND_REMOVE
                }
                else -> {
                    Log.d(TAG, "onStartCommand: null o acción desconocida, reiniciando foreground")
                    if (iniciarServicioForeground()) START_STICKY else STOP_FOREGROUND_REMOVE
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error en onStartCommand: ${e.message}")
            STOP_FOREGROUND_REMOVE
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        Log.d(TAG, "onBind called")
        return binder
    }

    private fun iniciarServicioForeground(): Boolean {
        return try {
            synchronized(this) {
                if (!isServiceRunning) {
                    startForeground(NOTIFICATION_ID, createNotification())
                    isServiceRunning = true
                    Log.d(TAG, "Foreground service started")
                } else {
                    Log.d(TAG, "Foreground service already running")
                }
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "iniciarServicioForeground: Failed to start service", e)
            false
        }
    }

    private fun detenerServicio() {
        synchronized(this) {
            isServiceRunning = false
            stopSelf()
        }
        Log.d(TAG, "Service stopped")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Tracking GPS",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Servicio de seguimiento de ubicación GPS"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tracking Activo")
            .setContentText("Tu ubicación está siendo rastreada")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .build()

    override fun onDestroy() {
        super.onDestroy()
        synchronized(this) { isServiceRunning = false }
        Log.d(TAG, "Service onDestroy")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "Task removed - stopping service")
        detenerServicio()
    }
}