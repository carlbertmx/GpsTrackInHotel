package com.example.gps1

import android.app.Application
import android.util.Log

class GpsApplication : Application() {

    companion object {
        private const val TAG = "GpsApplication"
    }

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Application onCreate")

        // Inicialización global de la aplicación
        setupExceptionHandling()
    }

    private fun setupExceptionHandling() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception in thread: ${thread.name}", throwable)

            // Aquí podrías guardar el error en analytics o enviarlo a un servidor
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "Low memory warning - cleaning up resources")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Log.d(TAG, "onTrimMemory level: $level")
    }
}