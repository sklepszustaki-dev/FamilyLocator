package pl.familylocator.child

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.location.Location
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityRecognitionClient
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.location.CurrentLocationRequest
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import pl.familylocator.shared.FirebaseRepository
import pl.familylocator.shared.settings
import java.util.UUID

class LocationTrackingService : Service() {
    private lateinit var locationClient: FusedLocationProviderClient
    private lateinit var offlineStore: OfflineLocationStore
    private lateinit var geofencingClient: com.google.android.gms.location.GeofencingClient
    private lateinit var activityRecognitionClient: ActivityRecognitionClient
    private var sensorManager: SensorManager? = null
    private var significantMotionSensor: Sensor? = null
    private var significantMotionRegistered = false
    private var activityTransitionsRegistered = false
    private var moving = false
    private var motionActivityActive = false
    private var activeIntervalMillis = 0L
    private var tripId = UUID.randomUUID().toString()
    private var lastMovingAtMillis = 0L
    private var lastStableLocation: Location? = null
    private var lastPersistedLocation: Location? = null
    private var lastPersistedAtMillis = 0L
    private var lastFreshLocationRequestAtMillis = 0L
    private var appVisible = false
    private var remoteBurst = false
    // Parent-controlled battery/accuracy trade-off (see parent app settings
    // slider). Defaults to BALANCED until the family document's value is
    // read, either from the Firestore listener below or from the last
    // cached value stored on this device.
    private var profileSettings: pl.familylocator.shared.LocationProfileSettings =
        pl.familylocator.shared.LocationProfile.BALANCED.settings()
    private var locationProfileListener: ListenerRegistration? = null
    private var audioRequestListener: ListenerRegistration? = null
    private var audioListenerSetupInProgress = false
    private var audioListenerRetryAttempts = 0
    private var lastAudioRequestSessionId: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioListenerRetry = Runnable {
        audioListenerSetupInProgress = false
        startAudioRequestListener()
    }
    private val visibleLocationHandler = Handler(Looper.getMainLooper())
    private val visibleLocationPoll = object : Runnable {
        override fun run() {
            if (!isHighFrequencyActive()) return
            requestFreshLocation("visible_poll")
            visibleLocationHandler.postDelayed(this, VISIBLE_POLL_MILLIS)
        }
    }

    private val significantMotionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            significantMotionRegistered = false
            Log.i(TAG, "MOTION_SIGNIFICANT_TRIGGERED")
            mainHandler.post {
                motionActivityActive = true
                requestLocationUpdates(force = true)
                requestFreshLocation("significant_motion")
                mainHandler.postDelayed({ registerSignificantMotionSensor() }, SENSOR_REREGISTER_DELAY_MILLIS)
            }
        }
    }

    private val callback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val location = result.lastLocation ?: return
            handleLocation(location)
        }
    }

    private fun handleLocation(location: Location) {
            val receivedAt = System.currentTimeMillis()
            val sourceTime = location.time
            val ageMillis = if (sourceTime > 0L) receivedAt - sourceTime else 0L
            if (ageMillis > MAX_ACCEPTED_LOCATION_AGE_MILLIS) {
                Log.w(TAG, "LOCATION_STALE ageMs=$ageMillis provider=${location.provider}")
                requestFreshLocation("stale_callback")
                return
            }
            val recordedAt = if (sourceTime > 0L && ageMillis >= -CLOCK_SKEW_MILLIS) {
                sourceTime
            } else {
                receivedAt
            }
            val previousStable = lastStableLocation
            val wasMoving = moving
            val displacementMeters = previousStable?.distanceTo(location) ?: 0f
            val accuracyBoundary = maxOf(
                MIN_REAL_MOVEMENT_METERS,
                location.accuracy + (previousStable?.accuracy ?: location.accuracy)
            )
            val nowMoving = previousStable != null &&
                displacementMeters >= accuracyBoundary &&
                ((location.hasSpeed() && location.speed >= MOVING_SPEED_THRESHOLD_METERS_PER_SECOND) ||
                    motionActivityActive)
            if (previousStable == null || nowMoving) lastStableLocation = Location(location)
            if (nowMoving) {
                if (lastMovingAtMillis == 0L || recordedAt - lastMovingAtMillis >= TRIP_BREAK_MILLIS) {
                    tripId = UUID.randomUUID().toString()
                }
                lastMovingAtMillis = recordedAt
            } else if (lastMovingAtMillis > 0L && recordedAt - lastMovingAtMillis >= TRIP_BREAK_MILLIS) {
                lastMovingAtMillis = 0L
            }

            if (nowMoving != moving) {
                moving = nowMoving
                requestLocationUpdates(force = true)
            }

            val receivedSincePersist = if (lastPersistedAtMillis == 0L) {
                Long.MAX_VALUE
            } else {
                receivedAt - lastPersistedAtMillis
            }
            val displacementSincePersist = lastPersistedLocation?.distanceTo(location) ?: Float.MAX_VALUE
            val shouldPersist = lastPersistedLocation == null ||
                nowMoving ||
                wasMoving ||
                isHighFrequencyActive() ||
                (receivedSincePersist >= IDLE_HEARTBEAT_MILLIS &&
                    displacementSincePersist >= IDLE_HEARTBEAT_DISTANCE_METERS)
            if (!shouldPersist) {
                updateNotification()
                return
            }

            val pendingId = offlineStore.insert(
                PendingLocation(
                    id = 0,
                    latitude = location.latitude,
                    longitude = location.longitude,
                    accuracyMeters = location.accuracy.toDouble(),
                    speedMetersPerSecond = location.speed.toDouble(),
                    batteryPercent = batteryPercent(),
                    moving = moving,
                    tripId = tripId,
                    recordedAtMillis = recordedAt
                )
            )
            lastPersistedLocation = Location(location)
            lastPersistedAtMillis = recordedAt
            // A GPS tracker reference device never opens a network write per
            // fix: it stores locally and uploads in batches. Writing one
            // Firestore document per point (every 2-3s while moving) was the
            // main source of extra data usage and battery drain from radio
            // wakeups. Every point now only goes to the local offline store;
            // LocationSyncWorker drains it in batches of up to 100.
            LocationSyncWorker.enqueue(this@LocationTrackingService)
            updateNotification()
    }

    override fun onCreate() {
        super.onCreate()
        if (!hasLocationPermission()) {
            Log.w(TAG, "LOCATION_SERVICE_SKIPPED location_permission_missing")
            stopSelf()
            return
        }
        locationClient = LocationServices.getFusedLocationProviderClient(this)
        geofencingClient = LocationServices.getGeofencingClient(this)
        activityRecognitionClient = ActivityRecognition.getClient(this)
        offlineStore = OfflineLocationStore(this)
        sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager
        significantMotionSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
        createNotificationChannel()
        // Apply the last known profile immediately (no network round-trip),
        // then refresh it from Firestore so a parent change takes effect
        // without the child needing to reopen the app.
        val cachedLevel = getSharedPreferences(CHILD_RUNTIME_PREFS, MODE_PRIVATE)
            .getInt(LOCATION_PROFILE_LEVEL_KEY, pl.familylocator.shared.LocationProfile.DEFAULT_LEVEL)
        profileSettings = pl.familylocator.shared.LocationProfile.fromLevel(cachedLevel).settings()
        startLocationProfileListener()
        val foregroundStarted = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        }.onFailure {
            Log.e(TAG, "LOCATION_SERVICE_FOREGROUND_FAILED", it)
        }.isSuccess
        if (!foregroundStarted) {
            stopSelf()
            return
        }
        requestLocationUpdates(force = true)
        registerActivityTransitions()
        registerSignificantMotionSensor()
        LocationSyncWorker.enqueue(this)
        refreshGeofences()
        startAudioRequestListener()
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { FirebaseRepository().ensureSignedIn() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasLocationPermission()) {
            Log.w(TAG, "LOCATION_SERVICE_STOPPED location_permission_missing")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_APP_VISIBLE -> {
                appVisible = true
                startVisibleLocationPolling()
                requestFreshLocation("app_visible")
            }
            ACTION_APP_HIDDEN -> {
                appVisible = false
                if (!remoteBurst) stopVisibleLocationPolling()
            }
            ACTION_REMOTE_BURST -> {
                remoteBurst = true
                startVisibleLocationPolling()
                requestFreshLocation("remote_burst")
                visibleLocationHandler.removeCallbacks(remoteBurstEnd)
                visibleLocationHandler.postDelayed(
                    remoteBurstEnd,
                    intent.getLongExtra(EXTRA_BURST_DURATION_MILLIS, DEFAULT_BURST_DURATION_MILLIS)
                )
            }
            ACTION_MOTION_STARTED -> {
                motionActivityActive = true
                requestLocationUpdates(force = true)
                requestFreshLocation("activity_motion")
            }
            ACTION_MOTION_STOPPED -> {
                motionActivityActive = false
                requestLocationUpdates(force = true)
            }
        }
        val forceRestart = intent?.action == ACTION_POWER_CONNECTED || intent?.action == ACTION_BOOT_COMPLETED
        requestLocationUpdates(force = forceRestart || appVisible)
        if (forceRestart) requestFreshLocation(intent?.action ?: "service_start")
        LocationSyncWorker.enqueue(this)
        refreshGeofences()
        if (audioRequestListener == null) startAudioRequestListener()
        return START_STICKY
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * FCM normally wakes the child app, but some Android/MIUI builds drop a
     * high-priority message after a long idle period. The location service is
     * already a visible foreground service, so it can watch the same session
     * document and start the intercom without requiring the child to unlock the
     * screen or open the app.
     */
    private fun startAudioRequestListener() {
        if (audioRequestListener != null || audioListenerSetupInProgress) return
        audioListenerSetupInProgress = true
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val repository = FirebaseRepository()
                repository.ensureSignedIn()
                val familyId = repository.currentFamilyId()
                    ?: getSharedPreferences(CHILD_RUNTIME_PREFS, MODE_PRIVATE)
                        .getString(FAMILY_ID_KEY, null)
                    ?: error("Brak rodziny dla nasłuchu interkomu")
                val childUid = FirebaseAuth.getInstance().currentUser?.uid
                    ?: error("Brak UID telefonu dziecka dla nasłuchu interkomu")
                withContext(Dispatchers.Main) {
                    if (audioRequestListener != null) {
                        audioListenerSetupInProgress = false
                        return@withContext
                    }
                    getSharedPreferences(CHILD_RUNTIME_PREFS, MODE_PRIVATE).edit()
                        .putString(FAMILY_ID_KEY, familyId)
                        .commit()
                    audioRequestListener = FirebaseFirestore.getInstance()
                        .collection("families").document(familyId)
                        .collection("audioSessions")
                        .whereEqualTo("childUid", childUid)
                        .addSnapshotListener { snapshot, error ->
                            if (error != null) {
                                Log.w(TAG, "AUDIO_MONITOR_FALLBACK_FAILED", error)
                                audioRequestListener?.remove()
                                audioRequestListener = null
                                scheduleAudioRequestListenerRetry("snapshot_error")
                                return@addSnapshotListener
                            }
                            val consent = getSharedPreferences("child_privacy", MODE_PRIVATE)
                                .getBoolean("intercom_consent", false)
                            if (!consent) {
                                Log.i(TAG, "AUDIO_MONITOR_FALLBACK_SKIPPED consent_missing")
                                return@addSnapshotListener
                            }
                            val now = System.currentTimeMillis()
                            val latestRequest = snapshot?.documents
                                ?.asSequence()
                                ?.filter { it.getString("status") == "REQUESTED" }
                                ?.filter { document ->
                                    val createdAt = document.getTimestamp("createdAt")
                                        ?.toDate()?.time
                                    createdAt != null && now - createdAt in 0..AUDIO_REQUEST_MAX_AGE_MILLIS
                                }
                                ?.maxByOrNull { document ->
                                    document.getTimestamp("createdAt")?.toDate()?.time ?: Long.MIN_VALUE
                                }
                            if (latestRequest != null) {
                                val sessionId = latestRequest.id
                                if (sessionId != lastAudioRequestSessionId) {
                                    lastAudioRequestSessionId = sessionId
                                    Log.i(TAG, "AUDIO_MONITOR_FALLBACK_REQUEST session=$sessionId")
                                    runCatching {
                                        ContextCompat.startForegroundService(
                                            this@LocationTrackingService,
                                            Intent(
                                                this@LocationTrackingService,
                                                AudioMonitorService::class.java
                                            ).apply {
                                                action = AudioMonitorService.ACTION_START
                                                putExtra(AudioMonitorService.EXTRA_FAMILY_ID, familyId)
                                                putExtra(AudioMonitorService.EXTRA_SESSION_ID, sessionId)
                                            }
                                        )
                                    }.onFailure {
                                        Log.e(TAG, "AUDIO_MONITOR_FALLBACK_START_FAILED", it)
                                    }
                                }
                            }
                        }
                    Log.i(TAG, "AUDIO_MONITOR_FALLBACK_LISTENING family=$familyId")
                    audioListenerSetupInProgress = false
                    audioListenerRetryAttempts = 0
                }
            }.onFailure {
                audioListenerSetupInProgress = false
                Log.w(TAG, "AUDIO_MONITOR_FALLBACK_SETUP_FAILED", it)
                scheduleAudioRequestListenerRetry("setup_failed")
            }
        }
    }

    /**
     * Watches `families/{familyId}.locationProfile`, set from the slider in
     * the parent app's settings screen. Applying it live (instead of only on
     * next app start) is what makes the slider actually useful.
     */
    private fun startLocationProfileListener() {
        if (locationProfileListener != null) return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val repository = FirebaseRepository()
                repository.ensureSignedIn()
                val familyId = repository.currentFamilyId()
                    ?: getSharedPreferences(CHILD_RUNTIME_PREFS, MODE_PRIVATE)
                        .getString(FAMILY_ID_KEY, null)
                    ?: error("Brak rodziny dla profilu lokalizacji")
                withContext(Dispatchers.Main) {
                    if (locationProfileListener != null) return@withContext
                    locationProfileListener = FirebaseFirestore.getInstance()
                        .collection("families").document(familyId)
                        .addSnapshotListener { snapshot, error ->
                            if (error != null) {
                                Log.w(TAG, "LOCATION_PROFILE_LISTEN_FAILED", error)
                                return@addSnapshotListener
                            }
                            val value = snapshot?.getString(pl.familylocator.shared.LocationProfile.FIELD)
                            applyLocationProfile(pl.familylocator.shared.LocationProfile.fromFirestoreValue(value))
                        }
                }
            }.onFailure {
                Log.w(TAG, "LOCATION_PROFILE_LISTEN_SETUP_FAILED", it)
            }
        }
    }

    private fun applyLocationProfile(profile: pl.familylocator.shared.LocationProfile) {
        val newSettings = profile.settings()
        if (newSettings == profileSettings) return
        profileSettings = newSettings
        getSharedPreferences(CHILD_RUNTIME_PREFS, MODE_PRIVATE).edit()
            .putInt(LOCATION_PROFILE_LEVEL_KEY, profile.level)
            .commit()
        Log.i(
            TAG,
            "LOCATION_PROFILE_APPLIED profile=$profile intervalMs=${newSettings.movingIntervalMillis} " +
                "minDistanceM=${newSettings.movingMinDistanceMeters} highAccuracy=${newSettings.highAccuracyWhileMoving}"
        )
        if (::locationClient.isInitialized) requestLocationUpdates(force = true)
    }

    private fun scheduleAudioRequestListenerRetry(reason: String) {
        if (audioRequestListener != null) return
        val delay = (AUDIO_LISTENER_RETRY_BASE_MILLIS shl
            audioListenerRetryAttempts.coerceAtMost(4)).coerceAtMost(AUDIO_LISTENER_RETRY_MAX_MILLIS)
        audioListenerRetryAttempts = (audioListenerRetryAttempts + 1).coerceAtMost(5)
        mainHandler.removeCallbacks(audioListenerRetry)
        Log.w(TAG, "AUDIO_MONITOR_FALLBACK_RETRY reason=$reason delayMs=$delay attempt=$audioListenerRetryAttempts")
        mainHandler.postDelayed(audioListenerRetry, delay)
    }

    private fun refreshGeofences() {
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        CoroutineScope(Dispatchers.IO).launch {
            val flags = runCatching {
                val repository = FirebaseRepository()
                val familyId = repository.currentFamilyId() ?: return@runCatching emptyList()
                repository.getFlags(familyId)
            }.getOrDefault(emptyList())
            runCatching { geofencingClient.removeGeofences(geofencePendingIntent).await() }
            if (flags.isEmpty()) return@launch
            val request = GeofencingRequest.Builder()
                .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER)
                .addGeofences(flags.map { flag ->
                    Geofence.Builder()
                        .setRequestId(flag.id)
                        .setCircularRegion(flag.latitude, flag.longitude, flag.radiusMeters.toFloat())
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                        .build()
                })
                .build()
            runCatching { geofencingClient.addGeofences(request, geofencePendingIntent).await() }
        }
    }

    private val geofencePendingIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(
            this, 7100, Intent(this, GeofenceReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun requestLocationUpdates(force: Boolean) {
        if (ActivityCompat.checkSelfPermission(
                this,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }

        val highFrequency = isHighFrequencyActive() || moving
        val interval = if (highFrequency) profileSettings.movingIntervalMillis else IDLE_INTERVAL_MILLIS
        if (!force && interval == activeIntervalMillis) return
        activeIntervalMillis = interval
        // A live-view request (app open / parent-requested burst) always
        // wants the best fix available; ordinary background movement
        // respects the parent's battery/accuracy slider.
        val useHighAccuracy = isHighFrequencyActive() ||
            (moving && profileSettings.highAccuracyWhileMoving)

        Log.i(
            TAG,
            "LOCATION_PROFILE highFrequency=$highFrequency moving=$moving " +
                "sensorActive=$motionActivityActive appVisible=$appVisible " +
                "remoteBurst=$remoteBurst intervalMs=$interval highAccuracy=$useHighAccuracy"
        )

        locationClient.removeLocationUpdates(callback)
        val request = LocationRequest.Builder(
            if (useHighAccuracy) Priority.PRIORITY_HIGH_ACCURACY else Priority.PRIORITY_BALANCED_POWER_ACCURACY,
            interval
        )
            .setMinUpdateIntervalMillis(
                if (highFrequency) profileSettings.minMovingIntervalMillis else MIN_IDLE_INTERVAL_MILLIS
            )
            .setMaxUpdateDelayMillis(interval)
            .setMinUpdateDistanceMeters(
                if (isHighFrequencyActive()) 0f else if (moving) profileSettings.movingMinDistanceMeters else IDLE_MIN_DISTANCE_METERS
            )
            .build()

        locationClient.requestLocationUpdates(request, callback, mainLooper)
    }

    private fun requestFreshLocation(reason: String) {
        if (!::locationClient.isInitialized ||
            ActivityCompat.checkSelfPermission(
                this,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val now = System.currentTimeMillis()
        if (now - lastFreshLocationRequestAtMillis < FRESH_LOCATION_REQUEST_COOLDOWN_MILLIS) return
        lastFreshLocationRequestAtMillis = now
        val powerManager = getSystemService(POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:location-refresh"
        )
        runCatching { wakeLock.acquire(FRESH_LOCATION_WAKE_LOCK_MILLIS) }
            .onFailure { Log.w(TAG, "LOCATION_WAKE_LOCK_FAILED reason=$reason", it) }
        val request = CurrentLocationRequest.Builder()
            .setPriority(Priority.PRIORITY_HIGH_ACCURACY)
            .setMaxUpdateAgeMillis(MAX_CURRENT_LOCATION_AGE_MILLIS)
            .setDurationMillis(FRESH_LOCATION_TIMEOUT_MILLIS)
            .build()
        Log.i(TAG, "LOCATION_FRESH_REQUEST reason=$reason")
        locationClient.getCurrentLocation(request, CancellationTokenSource().token)
            .addOnSuccessListener { location ->
                if (location == null) {
                    Log.w(TAG, "LOCATION_FRESH_EMPTY reason=$reason")
                } else {
                    Log.i(TAG, "LOCATION_FRESH_FIX reason=$reason ageMs=${System.currentTimeMillis() - location.time}")
                    handleLocation(location)
                }
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "LOCATION_FRESH_FAILED reason=$reason", error)
            }
            .addOnCompleteListener {
                if (wakeLock.isHeld) wakeLock.release()
            }
    }

    private fun registerSignificantMotionSensor() {
        val manager = sensorManager ?: return
        val sensor = significantMotionSensor ?: run {
            Log.i(TAG, "MOTION_SIGNIFICANT_UNAVAILABLE")
            return
        }
        if (significantMotionRegistered) return
        significantMotionRegistered = manager.requestTriggerSensor(significantMotionListener, sensor)
        Log.i(TAG, "MOTION_SIGNIFICANT_REGISTERED=$significantMotionRegistered")
    }

    private fun registerActivityTransitions() {
        if (checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.i(TAG, "MOTION_ACTIVITY_SKIPPED permission_missing")
            return
        }
        if (activityTransitionsRegistered) return
        val activities = listOf(
            com.google.android.gms.location.DetectedActivity.IN_VEHICLE,
            com.google.android.gms.location.DetectedActivity.ON_BICYCLE,
            com.google.android.gms.location.DetectedActivity.ON_FOOT,
            com.google.android.gms.location.DetectedActivity.WALKING,
            com.google.android.gms.location.DetectedActivity.RUNNING,
            com.google.android.gms.location.DetectedActivity.STILL
        )
        val transitions = activities.flatMap { activityType ->
            listOf(
                ActivityTransition.Builder()
                    .setActivityType(activityType)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build(),
                ActivityTransition.Builder()
                    .setActivityType(activityType)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                    .build()
            )
        }
        val request = ActivityTransitionRequest(transitions)
        activityRecognitionClient.requestActivityTransitionUpdates(request, motionPendingIntent)
            .addOnSuccessListener {
                activityTransitionsRegistered = true
                Log.i(TAG, "MOTION_ACTIVITY_REGISTERED")
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "MOTION_ACTIVITY_REGISTER_FAILED", error)
            }
    }

    private val motionPendingIntent: PendingIntent by lazy {
        PendingIntent.getBroadcast(
            this,
            MOTION_PENDING_INTENT_REQUEST_CODE,
            Intent(this, MotionActivityReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun batteryPercent(): Int =
        (getSystemService(BATTERY_SERVICE) as BatteryManager)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Udostępnianie lokalizacji",
            NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Family Locator")
            .setContentText(
                "Lokalizacja aktywna • oczekuje lokalnie: ${offlineStore.count()}"
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onDestroy() {
        stopVisibleLocationPolling()
        visibleLocationHandler.removeCallbacks(remoteBurstEnd)
        if (::locationClient.isInitialized) {
            locationClient.removeLocationUpdates(callback)
        }
        if (::activityRecognitionClient.isInitialized && activityTransitionsRegistered) {
            activityRecognitionClient.removeActivityTransitionUpdates(motionPendingIntent)
            activityTransitionsRegistered = false
        }
        if (significantMotionRegistered) {
            significantMotionSensor?.let { sensor ->
                sensorManager?.cancelTriggerSensor(significantMotionListener, sensor)
            }
            significantMotionRegistered = false
        }
        mainHandler.removeCallbacksAndMessages(null)
        sensorManager = null
        significantMotionSensor = null
        audioRequestListener?.remove()
        audioRequestListener = null
        locationProfileListener?.remove()
        locationProfileListener = null
        mainHandler.removeCallbacks(audioListenerRetry)
        audioListenerSetupInProgress = false
        if (::offlineStore.isInitialized) {
            offlineStore.close()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startVisibleLocationPolling() {
        visibleLocationHandler.removeCallbacks(visibleLocationPoll)
        visibleLocationHandler.post(visibleLocationPoll)
    }

    private fun stopVisibleLocationPolling() {
        visibleLocationHandler.removeCallbacks(visibleLocationPoll)
    }

    private val remoteBurstEnd = Runnable {
        remoteBurst = false
        if (!appVisible) {
            stopVisibleLocationPolling()
            requestLocationUpdates(force = true)
        }
    }

    private fun isHighFrequencyActive(): Boolean =
        appVisible || remoteBurst || motionActivityActive

    companion object {
        private const val TAG = "FamilyLocatorLocation"
        const val ACTION_POWER_CONNECTED =
            "pl.familylocator.child.action.POWER_CONNECTED"
        const val ACTION_BOOT_COMPLETED =
            "pl.familylocator.child.action.BOOT_COMPLETED"
        const val ACTION_APP_VISIBLE =
            "pl.familylocator.child.action.APP_VISIBLE"
        const val ACTION_APP_HIDDEN =
            "pl.familylocator.child.action.APP_HIDDEN"
        const val ACTION_REMOTE_BURST =
            "pl.familylocator.child.action.REMOTE_BURST"
        const val ACTION_MOTION_STARTED =
            "pl.familylocator.child.action.MOTION_STARTED"
        const val ACTION_MOTION_STOPPED =
            "pl.familylocator.child.action.MOTION_STOPPED"
        const val EXTRA_BURST_DURATION_MILLIS =
            "pl.familylocator.child.extra.BURST_DURATION_MILLIS"

        private const val CHANNEL_ID = "location_tracking"
        private const val NOTIFICATION_ID = 1001
        private const val VISIBLE_POLL_MILLIS = 3_000L
        private const val DEFAULT_BURST_DURATION_MILLIS = 40_000L
        private const val IDLE_INTERVAL_MILLIS = 3 * 60_000L
        private const val MIN_IDLE_INTERVAL_MILLIS = 2 * 60_000L
        private const val IDLE_MIN_DISTANCE_METERS = 50f
        private const val IDLE_HEARTBEAT_MILLIS = IDLE_INTERVAL_MILLIS
        private const val IDLE_HEARTBEAT_DISTANCE_METERS = 35f
        private const val MOVING_SPEED_THRESHOLD_METERS_PER_SECOND = 0.8f
        private const val MIN_REAL_MOVEMENT_METERS = 25f
        private const val TRIP_BREAK_MILLIS = 10 * 60 * 1000L
        private const val AUDIO_REQUEST_MAX_AGE_MILLIS = 10 * 60 * 1000L
        private const val MOTION_PENDING_INTENT_REQUEST_CODE = 7200
        private const val MAX_ACCEPTED_LOCATION_AGE_MILLIS = 10 * 60 * 1000L
        private const val CLOCK_SKEW_MILLIS = 2 * 60 * 1000L
        private const val MAX_CURRENT_LOCATION_AGE_MILLIS = 5_000L
        private const val FRESH_LOCATION_TIMEOUT_MILLIS = 15_000L
        private const val FRESH_LOCATION_WAKE_LOCK_MILLIS = 20_000L
        private const val FRESH_LOCATION_REQUEST_COOLDOWN_MILLIS = 30_000L
        private const val SENSOR_REREGISTER_DELAY_MILLIS = 1_000L
        private const val CHILD_RUNTIME_PREFS = "child_runtime"
        private const val FAMILY_ID_KEY = "familyId"
        private const val LOCATION_PROFILE_LEVEL_KEY = "locationProfileLevel"
        private const val AUDIO_LISTENER_RETRY_BASE_MILLIS = 5_000L
        private const val AUDIO_LISTENER_RETRY_MAX_MILLIS = 60_000L
    }
}
