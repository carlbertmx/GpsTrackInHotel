package com.example.gps1

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.gps1.databinding.ActivityMainBinding
import com.google.android.gms.location.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.DecimalFormat
import java.util.*
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity(), SensorEventListener {

    companion object {
        private const val TAG = "MainActivity"
        private const val SAVE_INTERVAL_MS = 30000L
        private const val GEOCODE_MIN_INTERVAL_DIST = 50f
        private const val SENSOR_UPDATE_THROTTLE_MS = 100L
        private const val MAX_BUFFER_SIZE = 1000
        private const val MAX_TRACKING_DURATION_MS = 3 * 60 * 60 * 1000L
        private const val MAX_SAVE_RETRIES = 3
        private const val UI_UPDATE_THROTTLE_WALKING_MS = 1000L
        private const val UI_UPDATE_THROTTLE_CYCLING_MS = 750L
        private const val UI_UPDATE_THROTTLE_DRIVING_MS = 500L
        private const val TIMEOUT_GEOCODER = 5000L
        private const val MAX_GEOCODE_FAILURES = 3
        private const val GEOCODE_RETRY_DELAY_MS = 30000L

        private val decimalFormat = DecimalFormat("#.##")
    }

    private lateinit var sensorManager: SensorManager
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private var locationCallback: LocationCallback? = null
    private var locationRequest: LocationRequest? = null
    private lateinit var locationManager: LocationManager
    private lateinit var sharedPreferences: SharedPreferences

    private lateinit var trackingConfigManager: TrackingConfigManager
    private var currentPreset: String = "walking"

    private val totalDistanceReal = AtomicReference(0.0)
    private val totalDistanceDisplay = AtomicReference(0.0)
    private val speedSamples = AtomicInteger(0)
    private val maxSpeed = AtomicReference(0f)
    private val totalSpeed = AtomicReference(0.0)
    private val isTracking = AtomicBoolean(false)
    private val lastLocation = AtomicReference<Location?>(null)
    private val currentTrackId = AtomicLong(-1L)
    private val lastSaveTime = AtomicLong(0)
    private val lastUIUpdateTime = AtomicLong(0)
    private val trackingStartTime = AtomicLong(0)
    private val saveRetryCount = AtomicInteger(0)
    private val saveMutex = Mutex()
    private val geocodeMutex = Mutex()
    private val locationMutex = Mutex()
    private var lastSensorUpdateTime = 0L
    private var lastProcessedLocation: Location? = null
    private var lastGeocodeLocation: Location? = null

    private var lastValidAddress: String? = null
    private val geocodeFailureCount = AtomicInteger(0)
    private var isGeocodeSuspended = AtomicBoolean(false)
    private var geocodeSuspendTime = AtomicLong(0L)

    private val locationBuffer = LinkedBlockingDeque<Pair<Long, Location>>(MAX_BUFFER_SIZE)
    private val saveChannel = Channel<Unit>(Channel.CONFLATED)
    private val geocodeQueue = Channel<Location>(Channel.CONFLATED)

    private lateinit var dbHelper: SQLiteHelper

    private var _binding: ActivityMainBinding? = null
    private val binding get() = _binding!!

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var saveJob: Job? = null
    private var timerJob: Job? = null
    private var geocodeWorker: Job? = null
    private val geocoder by lazy { Geocoder(this, Locale.getDefault()) }

    private val sensorActor = scope.actor<SensorEvent>(Dispatchers.Default) {
        for (event in channel) {
            KalmanFilterManager.onSensorEvent(event)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.all { it.value }
        if (allGranted) {
            showToast("Todos los permisos concedidos")
            if (isTracking.get()) {
                startTracking()
            }
        } else {
            val permanentlyDenied = permissions.keys.any {
                !shouldShowRequestPermissionRationale(it) &&
                        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
            }
            if (permanentlyDenied) {
                showToast("Permisos denegados. Por favor, habilítalos en la configuración de la aplicación.")
            } else {
                showToast("Se necesitan todos los permisos para rastrear")
            }
        }
    }

    private val gpsStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == LocationManager.PROVIDERS_CHANGED_ACTION) {
                val isGpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                if (!isGpsEnabled && isTracking.get()) {
                    showToast("GPS deshabilitado - Pausando rastreo")
                    stopTracking()
                }
            }
        }
    }

    private val permissionStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "android.intent.action.APP_PERMISSIONS_CHANGED") {
                if (hasPermissions()) {
                    Log.d(TAG, "Permisos concedidos. Reiniciando actualizaciones.")
                    if (isTracking.get()) {
                        restartLocationUpdates()
                    }
                } else {
                    Log.d(TAG, "Permisos revocados. Deteniendo rastreo.")
                    stopTracking()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        _binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sharedPreferences = getSharedPreferences("tracking_params", Context.MODE_PRIVATE)
        trackingConfigManager = TrackingConfigManager(this)

        initializeViews()
        setupDatabase()
        setupLocationServices()
        setupButtonListeners()
        setupRadioGroup()
        updateModeUI()
        setupSaveChannelConsumer()
        setupGeocodeWorker()
    }

    private fun setupGeocodeWorker() {
        geocodeWorker = scope.launch(Dispatchers.IO) {
            for (location in geocodeQueue) {
                if (isGeocodeSuspended.get()) {
                    val currentTime = System.currentTimeMillis()
                    if (currentTime - geocodeSuspendTime.get() > GEOCODE_RETRY_DELAY_MS) {
                        isGeocodeSuspended.set(false)
                        geocodeFailureCount.set(0)
                    } else {
                        continue
                    }
                }

                try {
                    geocodeMutex.withLock {
                        val direcciones = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            withTimeout(TIMEOUT_GEOCODER) {
                                geocoder.getFromLocation(location.latitude, location.longitude, 1)
                            }
                        } else {
                            @Suppress("DEPRECATION")
                            withTimeout(TIMEOUT_GEOCODER) {
                                geocoder.getFromLocation(location.latitude, location.longitude, 1)
                            }
                        }
                        val textoDireccion = direcciones?.firstOrNull()?.getAddressLine(0) ?: "---"
                        lastValidAddress = textoDireccion
                        geocodeFailureCount.set(0)

                        withContext(Dispatchers.Main) {
                            binding.addressTextView.text = textoDireccion
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error en geocodificación: ${e.message}")
                    val failures = geocodeFailureCount.incrementAndGet()

                    if (failures >= MAX_GEOCODE_FAILURES) {
                        isGeocodeSuspended.set(true)
                        geocodeSuspendTime.set(System.currentTimeMillis())
                        Log.w(TAG, "Geocodificación suspendida temporalmente debido a múltiples fallos")
                    }

                    withContext(Dispatchers.Main) {
                        binding.addressTextView.text = lastValidAddress ?: "Error obteniendo dirección"
                    }
                }
            }
        }
    }

    private fun setupSaveChannelConsumer() {
        saveJob = scope.launch(Dispatchers.IO) {
            for (signal in saveChannel) {
                saveBufferToDatabase()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val gpsIntentFilter = IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION)
        val permIntentFilter = IntentFilter("android.intent.action.APP_PERMISSIONS_CHANGED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            registerReceiver(gpsStatusReceiver, gpsIntentFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(permissionStatusReceiver, permIntentFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(gpsStatusReceiver, gpsIntentFilter)
            registerReceiver(permissionStatusReceiver, permIntentFilter)
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(gpsStatusReceiver)
            unregisterReceiver(permissionStatusReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Receiver no estaba registrado: ${e.message}")
        }
    }

    override fun onResume() {
        super.onResume()
        setupSensors()
        requestPermissions()
        updateUIState()
    }

    private fun initializeViews() {
        // Las vistas se acceden a través del binding seguro
    }

    private fun setupDatabase() {
        dbHelper = SQLiteHelper(this)
    }

    private fun setupLocationServices() {
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
    }

    private fun setupSensors() {
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_GYROSCOPE, Sensor.TYPE_MAGNETIC_FIELD)
            .mapNotNull { sensorManager.getDefaultSensor(it) }
            .forEach { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    private fun setupRadioGroup() {
        binding.radioGroupModos.setOnCheckedChangeListener { _, checkedId ->
            currentPreset = when (checkedId) {
                binding.rbModoCaminata.id -> "walking"
                binding.rbModoBicicleta.id -> "cycling"
                binding.rbModoConduccion.id -> "driving"
                else -> "walking"
            }
            applyPresetConfig(currentPreset)
            updateModeUI()
            if (isTracking.get()) restartLocationUpdates()
        }
        binding.rbModoCaminata.isChecked = true
    }

    private fun setupButtonListeners() {
        binding.botonIniciar.setOnClickListener {
            if (hasPermissions()) {
                startTracking()
            } else {
                showToast("Primero concede los permisos de ubicación")
                requestPermissions()
            }
        }

        binding.botonParar.setOnClickListener { stopTracking() }

        binding.botonParametrosAvanados.setOnClickListener {
            showToast("Función de parámetros avanzados aún no implementada.")
        }
    }

    private fun applyPresetConfig(presetName: String) {
        val config = when(presetName) {
            "walking" -> TrackingPresets.WALKING
            "cycling" -> TrackingPresets.CYCLING
            "driving" -> TrackingPresets.DRIVING
            else -> TrackingPresets.WALKING
        }
        trackingConfigManager.applyPreset(config)
    }

    private fun updateModeUI() {
        val (modeName, colorHex) = when(currentPreset) {
            "walking" -> Pair("Modo Caminata", "#4CAF50")
            "cycling" -> Pair("Modo Bicicleta", "#FF9800")
            else -> Pair("Modo Conducción", "#2196F3")
        }

        runOnUiThread {
            binding.modeTextView.text = modeName
            binding.modeTextView.setBackgroundColor(android.graphics.Color.parseColor(colorHex))
            updateStatusText()
        }
    }

    private fun updateStatusText() {
        val modeName = when(currentPreset) {
            "walking" -> "Modo Caminata"
            "cycling" -> "Modo Bicicleta"
            else -> "Modo Conducción"
        }
        val currentAccuracy = lastLocation.get()?.accuracy ?: 100f
        val config = trackingConfigManager.getConfig()
        val gpsStatus = if (currentAccuracy > config.accuracyThreshold * 1.5) " - Señal débil" else ""

        runOnUiThread {
            binding.statusTextView.text = if (isTracking.get()) "RASTREANDO - $modeName$gpsStatus" else "LISTO - $modeName"
        }
    }

    private fun resetTrackingState() {
        lastLocation.set(null)
        lastProcessedLocation = null
        lastGeocodeLocation = null
        totalDistanceReal.set(0.0)
        totalDistanceDisplay.set(0.0)
        maxSpeed.set(0f)
        speedSamples.set(0)
        totalSpeed.set(0.0)
        locationBuffer.clear()
        lastSaveTime.set(System.currentTimeMillis())
        lastUIUpdateTime.set(0)
        lastValidAddress = null
        geocodeFailureCount.set(0)
        isGeocodeSuspended.set(false)
    }

    private fun startTracking() {
        if (!hasPermissions()) {
            showToast("Primero concede los permisos de ubicación")
            requestPermissions()
            return
        }
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            showToast("GPS deshabilitado. Por favor, habilítalo para iniciar el rastreo.")
            return
        }

        if (isTracking.compareAndSet(false, true)) {
            try {
                resetTrackingState()
                currentTrackId.set(dbHelper.createNewTrack(System.currentTimeMillis(), currentPreset))
                trackingStartTime.set(System.currentTimeMillis())

                startForegroundService()
                createLocationRequest()
                startLocationUpdates()

                startTrackingTimer()
                updateStatusText()
                showToast("Rastreo iniciado ✓")
            } catch (e: Exception) {
                isTracking.set(false)
                Log.e(TAG, "Error al iniciar: ${e.message}")
                showToast("Error al iniciar rastreo")
            }
        }
    }

    private fun stopTracking() {
        if (isTracking.compareAndSet(true, false)) {
            try {
                scope.launch {
                    saveChannel.trySend(Unit)

                    val samples = speedSamples.get()
                    val avgSpeed = if (samples > 0) totalSpeed.get() / samples else 0.0
                    dbHelper.updateTrack(currentTrackId.get(), System.currentTimeMillis(),
                        totalDistanceReal.get().toFloat(),
                        maxSpeed.get(),
                        avgSpeed.toFloat())

                    try {
                        stopService(Intent(this@MainActivity, TrackingService::class.java))
                    } catch (e: Exception) {
                        Log.w(TAG, "Servicio ya detenido o no existe: ${e.message}")
                    }
                    withContext(Dispatchers.Main) {
                        updateStatusText()
                        showToast("Rastreo detenido")
                    }
                }
                stopLocationUpdates()
                timerJob?.cancel()
            } catch (e: Exception) {
                Log.e(TAG, "Error al detener: ${e.message}")
                isTracking.set(false) // Aseguramos que el estado se resetee incluso en caso de error
            }
        }
    }

    private fun startTrackingTimer() {
        timerJob?.cancel()
        timerJob = scope.launch(Dispatchers.Default) {
            delay(MAX_TRACKING_DURATION_MS)
            withContext(Dispatchers.Main) {
                if (isTracking.get()) {
                    showToast("Duración máxima de rastreo alcanzada. Deteniendo el servicio.")
                    stopTracking()
                }
            }
        }
    }

    private fun startForegroundService() {
        val serviceIntent = Intent(this, TrackingService::class.java).apply {
            action = TrackingService.ACTION_START
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting service: ${e.message}")
        }
    }

    private fun createLocationRequest() {
        val config = trackingConfigManager.getConfig()
        locationRequest = LocationRequest.Builder(
            when(currentPreset) {
                "walking" -> Priority.PRIORITY_HIGH_ACCURACY
                "cycling" -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
                else -> Priority.PRIORITY_LOW_POWER
            }, config.minUpdateInterval
        )
            .setMinUpdateIntervalMillis(config.minUpdateInterval)
            .setMinUpdateDistanceMeters(config.minUpdateDistance)
            .build()

        val throttleMs = max(100L, config.minUpdateInterval.toLong())

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                scope.launch {
                    locationMutex.withLock {
                        result.locations.forEach { location ->
                            val currentTime = System.currentTimeMillis()
                            val lastLoc = lastProcessedLocation
                            if (lastLoc == null || currentTime - lastLoc.time > throttleMs) {
                                if (isValidLocation(location, lastLoc)) {
                                    handleNewLocation(location)
                                    lastProcessedLocation = location
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isValidLocation(loc: Location, lastLoc: Location?): Boolean {
        val baseAccuracyThreshold = when(currentPreset) {
            "walking" -> 20f
            "cycling" -> 30f
            "driving" -> 50f
            else -> 25f
        }
        val speed = if (lastLoc != null && (loc.time - lastLoc.time) > 0) loc.distanceTo(lastLoc) / ((loc.time - lastLoc.time) / 1000.0) else 0.0
        val dynamicAccuracyThreshold = baseAccuracyThreshold + (speed * 0.5).toFloat()
        if (loc.accuracy > dynamicAccuracyThreshold) {
            Log.w(TAG, "Ubicación filtrada por baja precisión: ${loc.accuracy}m (Límite: $dynamicAccuracyThreshold)")
            return false
        }
        val currentTime = System.currentTimeMillis()
        if (loc.time > currentTime + 60000 || loc.time < currentTime - 60000) {
            Log.w(TAG, "Ubicación filtrada por timestamp inválido: ${loc.time} vs $currentTime")
            return false
        }
        if (lastLoc != null) {
            val dist = loc.distanceTo(lastLoc)
            val timeDiff = (loc.time - lastLoc.time) / 1000.0
            val plausibleSpeed = when(currentPreset) {
                "walking" -> 5.0
                "cycling" -> 15.0
                "driving" -> 50.0
                else -> 10.0
            }
            if (timeDiff > 0 && dist / timeDiff > plausibleSpeed * 1.5) {
                Log.w(TAG, "Salto GPS detectado. Ignorando distancia: ${decimalFormat.format(dist)} m (Velocidad: ${decimalFormat.format(dist/timeDiff)} m/s)")
                return false
            }
        }
        return loc.accuracy > 0 &&
                loc.latitude in -90.0..90.0 &&
                loc.longitude in -180.0..180.0
    }

    private fun handleNewLocation(location: Location) {
        val lastLoc = lastLocation.get()
        val filtered = KalmanFilterManager.aplicarFiltroSeguro(location, lastLoc) ?: return
        lastLocation.set(filtered)
        val dist = lastLoc?.let { it.distanceTo(filtered).toDouble() } ?: 0.0
        val timeDiff = if (lastLoc != null) (filtered.time - lastLoc.time) / 1000.0 else 0.0
        val plausibleSpeed = when(currentPreset) {
            "walking" -> 5.0
            "cycling" -> 15.0
            "driving" -> 50.0
            else -> 10.0
        }
        if (timeDiff > 0 && dist / timeDiff > plausibleSpeed * 1.5) {
            Log.w(TAG, "Salto GPS extremo detectado. Ignorando distancia: ${decimalFormat.format(dist)} m (Velocidad: ${decimalFormat.format(dist/timeDiff)} m/s)")
        } else {
            if (filtered.accuracy <= (when(currentPreset) { "walking" -> 20f; "cycling" -> 30f; "driving" -> 50f; else -> 25f })) {
                if (dist > 1.0) {
                    totalDistanceReal.updateAndGet { it + dist }
                    val currentSpeed = filtered.speed * 3.6f
                    val validSpeed = currentSpeed.coerceIn(0f, 200f)
                    val config = trackingConfigManager.getConfig()
                    if (validSpeed > config.minSpeedThreshold) {
                        totalDistanceDisplay.updateAndGet { it + dist }
                    }
                }
            }
        }
        if (filtered.hasSpeed()) {
            val currentSpeed = filtered.speed * 3.6f
            val validSpeed = currentSpeed.coerceIn(0f, 200f)
            maxSpeed.updateAndGet { max(it, validSpeed) }
            speedSamples.incrementAndGet()
            totalSpeed.updateAndGet { it + validSpeed }
        }

        // Prevenir crecimiento ilimitado del buffer
        if (locationBuffer.size >= MAX_BUFFER_SIZE) {
            locationBuffer.pollFirst()
        }
        locationBuffer.add(System.currentTimeMillis() to filtered)

        val currentTime = System.currentTimeMillis()
        val batchThreshold = when (currentPreset) {
            "walking" -> 25
            "cycling" -> 50
            "driving" -> 100
            else -> 50
        }
        if (currentTime - lastSaveTime.get() > SAVE_INTERVAL_MS || locationBuffer.size >= batchThreshold) {
            scope.launch { saveChannel.trySend(Unit).onFailure { Log.w(TAG, "No se pudo enviar señal de guardado") } }
            lastSaveTime.set(currentTime)
        }
        updateUIThrottled(filtered)

        if(binding.checkboxGeocode.isChecked && !isGeocodeSuspended.get()) {
            scope.launch(Dispatchers.IO) {
                geocodeMutex.withLock {
                    if (lastGeocodeLocation == null || filtered.distanceTo(lastGeocodeLocation!!) >= GEOCODE_MIN_INTERVAL_DIST) {
                        lastGeocodeLocation = filtered
                        geocodeQueue.trySend(filtered).onFailure {
                            Log.w(TAG, "No se pudo enviar ubicación a la cola de geocoding.")
                        }
                    }
                }
            }
        }
    }

    private fun updateUIThrottled(loc: Location) {
        val now = System.currentTimeMillis()
        val throttleMs = when (currentPreset) {
            "walking" -> UI_UPDATE_THROTTLE_WALKING_MS
            "cycling" -> UI_UPDATE_THROTTLE_CYCLING_MS
            "driving" -> UI_UPDATE_THROTTLE_DRIVING_MS
            else -> UI_UPDATE_THROTTLE_WALKING_MS
        }
        if (now - lastUIUpdateTime.get() > throttleMs) {
            lastUIUpdateTime.set(now)
            updateUIState(loc)
        }
    }

    private suspend fun saveBufferToDatabase() = saveMutex.withLock {
        if (locationBuffer.isEmpty() || currentTrackId.get() == -1L) return@withLock

        val pointsToSave = mutableListOf<Pair<Long, Location>>()
        locationBuffer.drainTo(pointsToSave)
        if (pointsToSave.isEmpty()) return@withLock

        try {
            dbHelper.insertTrackPointsBulk(currentTrackId.get(), pointsToSave)
            saveRetryCount.set(0)
            Log.d(TAG, "Puntos guardados con éxito en la base de datos.")
        } catch (e: Exception) {
            Log.e(TAG, "Error saving points: ${e.message}")
            if (saveRetryCount.get() < MAX_SAVE_RETRIES) {
                saveRetryCount.incrementAndGet()
                // Reinsertar puntos manteniendo el límite del buffer
                pointsToSave.reversed().forEach { point ->
                    if (locationBuffer.size < MAX_BUFFER_SIZE) {
                        locationBuffer.addFirst(point)
                    }
                }
                Log.w(TAG, "Reinyectando puntos al buffer. Intento: ${saveRetryCount.get()}. Esperando para reintentar...")
                delay(200L * saveRetryCount.get())
                scope.launch { saveChannel.trySend(Unit).onFailure { Log.w(TAG, "Fallo al enviar señal de reintento de guardado.") } }
            } else {
                Log.w(TAG, "Máximos reintentos alcanzados. Descartando ${pointsToSave.size} puntos.")
                saveRetryCount.set(0)
            }
        }
    }

    private fun updateUIState(loc: Location? = lastLocation.get()) {
        runOnUiThread {
            loc?.let {
                val config = trackingConfigManager.getConfig()
                binding.locationTextView.text = "Lat: %.6f, Lon: %.6f".format(it.latitude, it.longitude)
                binding.accuracyTextView.text = "Precisión: ${decimalFormat.format(it.accuracy)} m"
                val thresholdHalf = (config.accuracyThreshold / 2).takeIf { t -> t > 0 } ?: 1.0f
                val quality = max(0f, min(100f, (100 - (it.accuracy / thresholdHalf * 100)))).toInt()
                binding.qualityTextView.text = "Calidad GPS: $quality%"
                val displaySpeed = if (it.speed * 3.6f < config.minSpeedThreshold) 0f else it.speed * 3.6f
                binding.speedTextView.text = "Velocidad: ${decimalFormat.format(displaySpeed)} km/h"
            } ?: run {
                binding.locationTextView.text = "---"
                binding.accuracyTextView.text = "---"
                binding.qualityTextView.text = "---"
                binding.speedTextView.text = "---"
            }
            binding.distanceTextView.text = "Distancia: ${decimalFormat.format(totalDistanceDisplay.get())} m"

            // Mostrar estado de geocodificación si está suspendida
            if (isGeocodeSuspended.get()) {
                binding.addressTextView.text = "Geocodificación suspendida temporalmente"
            }
        }
    }

    private fun hasPermissions(): Boolean {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return perms.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun requestPermissions() {
        val permissionsToRequest = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            permissionsToRequest.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val showRationale = permissionsToRequest.any {
            shouldShowRequestPermissionRationale(it)
        }
        if (showRationale) {
            showToast("Necesitamos los permisos de ubicación para rastrear. Por favor, concédelos en el siguiente cuadro de diálogo.")
        }
        permissionLauncher.launch(permissionsToRequest.toTypedArray())
    }

    private fun showToast(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startLocationUpdates() {
        if (!hasPermissions()) return
        try {
            val request = locationRequest ?: return
            val callback = locationCallback ?: return
            fusedLocationClient.requestLocationUpdates(request, callback, mainLooper)
            Log.d(TAG, "Actualizaciones de ubicación iniciadas")
        } catch (e: SecurityException) {
            Log.e(TAG, "Error de permisos: ${e.message}")
            showToast("Error de permisos de ubicación")
        } catch (e: Exception) {
            Log.e(TAG, "Error al iniciar location updates: ${e.message}")
        }
    }

    private fun stopLocationUpdates() {
        try {
            locationCallback?.let {
                fusedLocationClient.removeLocationUpdates(it)
                Log.d(TAG, "Actualizaciones de ubicación detenidas")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error al detener location updates: ${e.message}")
        }
    }

    private fun restartLocationUpdates() {
        stopLocationUpdates()
        createLocationRequest()
        startLocationUpdates()
    }

    override fun onSensorChanged(event: SensorEvent) {
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastSensorUpdateTime > SENSOR_UPDATE_THROTTLE_MS) {
            lastSensorUpdateTime = currentTime
            try {
                scope.launch(Dispatchers.Default) {
                    sensorActor.trySend(event).getOrThrow()
                }
            } catch (e: CancellationException) {
                Log.w(TAG, "Actor de sensor ya cerrado. Ignorando evento.")
            } catch (e: Exception) {
                Log.e(TAG, "Error enviando evento al sensor actor: ${e.message}")
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onPause() {
        super.onPause()
        // No cancelamos el timer aquí para evitar problemas si la app vuelve rápido
    }

    override fun onDestroy() {
        super.onDestroy()
        stopLocationUpdates()
        saveJob?.cancel()
        geocodeWorker?.cancel()
        timerJob?.cancel()
        sensorActor.close()
        saveChannel.close()
        geocodeQueue.close()
        scope.cancel()
        dbHelper.closeSafely()
        sensorManager.unregisterListener(this)

        // Liberar binding para evitar fugas de memoria
        _binding = null
    }
}