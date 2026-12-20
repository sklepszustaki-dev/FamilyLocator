package pl.familylocator.child

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

class AudioMonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var factory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peer: PeerConnection? = null
    private var audioAnchorPeer: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var sessionAudioTrack: AudioTrack? = null
    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int? = null
    private var previousMicrophoneMute: Boolean? = null
    private var audioInputConfigured = false
    @Volatile
    private var audioPrewarmed = false
    private var peerFactoryInitialized = false
    @Volatile
    private var audioRecordStarted = false
    @Volatile
    private var audioRecordFailed = false
    @Volatile
    private var iceConnected = false
    private var sessionListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var parentCandidatesListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var sessionRef: com.google.firebase.firestore.DocumentReference? = null
    private var answerCreated = false
    private var lastOfferDescription: String? = null
    private var remoteOfferSet = false
    private val pendingParentCandidates = mutableListOf<IceCandidate>()
    private val seenParentCandidateKeys = mutableSetOf<String>()
    private var starting = false
    private var armed = false
    private var armedListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var lastArmedRequestSessionId: String? = null
    private var pendingSessionRetryKey: String? = null
    private var pendingSessionFamilyId: String? = null
    private var pendingSessionId: String? = null
    private var activeSessionFamilyId: String? = null
    private var activeSessionId: String? = null
    private var retriedSessionId: String? = null
    // A request can arrive while the preceding peer is being released.
    // Keep only the newest request; never open a second recorder in parallel.
    private var queuedDuringStop: Pair<String, String>? = null
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT && intent.action != Intent.ACTION_SCREEN_ON) return
            if (!armed || peer != null || starting || stopping) return
            mainHandler.post {
                if (armed && peer == null && !starting && !stopping) {
                    Log.i(TAG, "AUDIO_MONITOR_SCREEN_READY action=${intent.action}")
                    if (pendingSessionId != null) {
                        prewarmAudioInput()
                        retryPendingSessionIfReady()
                    }
                }
            }
        }
    }
    private val sessionTimeout = Runnable {
        if (peer != null && (!iceConnected || !audioRecordStarted)) {
            Log.w(TAG, "AUDIO_MONITOR_NEGOTIATION_TIMEOUT")
            val retryFamilyId = activeSessionFamilyId
            val retrySessionId = activeSessionId
            if (!retryFamilyId.isNullOrBlank() && !retrySessionId.isNullOrBlank() && retriedSessionId != retrySessionId) {
                retriedSessionId = retrySessionId
                queuedDuringStop = retryFamilyId to retrySessionId
                Log.i(TAG, "AUDIO_MONITOR_NEGOTIATION_RETRY_QUEUED session=$retrySessionId")
            }
            sessionRef?.set(
                mapOf(
                    "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED,
                    "errorCode" to "NEGOTIATION_TIMEOUT",
                    "errorMessage" to if (iceConnected) {
                        "Android nie udostępnił toru mikrofonu"
                    } else {
                        "Brak połączenia z telefonem rodzica"
                    },
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
            updateNotification("Interkom niedostępny — przekroczono czas łączenia")
            stopSession(pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED)
        }
    }
    private val disconnectedTimeout = Runnable {
        if (peer != null && !iceConnected) {
            Log.i(TAG, "AUDIO_MONITOR_DISCONNECTED_TIMEOUT")
            stopSession()
        }
    }
    @Volatile
    private var stopping = false
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var microphoneForegroundStarted = false
    // Samples are delivered from WebRTC's audio thread while the service
    // checks readiness on the main thread. Without a volatile timestamp the
    // main thread could keep seeing the old value and open a second
    // AudioRecord after a session ended.
    @Volatile
    private var lastCaptureSampleAt = 0L
    private var micRetrySessionId: String? = null
    private var micRetryAttempts = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != ACTION_STOP && action != ACTION_DISARM && !armed) {
            // FCM and the Firestore fallback can create a fresh service
            // instance after the OEM has reclaimed the old process. Restore
            // the durable child consent/armed state before handling a request,
            // otherwise ACTION_START skips the prewarmed microphone path.
            armed = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
                .getBoolean(ARMED_KEY, false)
        }
        when (action) {
            ACTION_STOP -> {
                stopSession()
                // STOP ends only the current remote session.  A consented,
                // foreground armed service must remain restartable so the
                // next parent request can arrive while the screen is locked.
                return if (armed) START_STICKY else START_NOT_STICKY
            }
            ACTION_DISARM -> {
                disarm()
                return START_NOT_STICKY
            }
            ACTION_ARM -> {
                armed = true
                getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                    .putBoolean(ARMED_KEY, true)
                    .commit()
                startArmedMode()
            }
            ACTION_START -> {
                if (stopping) {
                    val familyId = intent.getStringExtra(EXTRA_FAMILY_ID)
                    val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                    if (!familyId.isNullOrBlank() && !sessionId.isNullOrBlank()) {
                        queuedDuringStop = familyId to sessionId
                        Log.i(TAG, "AUDIO_MONITOR_QUEUED_DURING_STOP session=$sessionId")
                    }
                    return START_STICKY
                }
                if (peer != null || starting) {
                    Log.w(TAG, "AUDIO_MONITOR_START_IGNORED existing_session")
                    // A duplicate request must not downgrade the armed service
                    // to a kill-on-process-death service. The already running
                    // session owns the microphone and will finish on its own.
                    return START_REDELIVER_INTENT
                }
                val familyId = intent.getStringExtra(EXTRA_FAMILY_ID)
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                if (!familyId.isNullOrBlank() && !sessionId.isNullOrBlank()) {
                    val consented = getSharedPreferences("child_privacy", MODE_PRIVATE)
                        .getBoolean("intercom_consent", false)
                    if (consented && hasMicrophonePermission()) {
                        // A parent request is an explicit session request. If
                        // an OEM recreated the service after the first arm,
                        // restore the durable armed path before opening the
                        // session so later requests do not depend on another
                        // manual tap on the child's phone.
                        armed = true
                        getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                            .putBoolean(ARMED_KEY, true)
                            .commit()
                        Log.i(TAG, "AUDIO_MONITOR_AUTO_ARMED_FROM_REQUEST")
                        startArmedMode()
                    }
                    getSharedPreferences(CHILD_RUNTIME_PREFS, MODE_PRIVATE).edit()
                        .putString(CHILD_FAMILY_ID_KEY, familyId)
                        .commit()
                    getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                        .putString(FAMILY_ID_KEY, familyId)
                        .putString(SESSION_ID_KEY, sessionId)
                        .commit()
                    startSession(familyId, sessionId)
                }
            }
        }
        if (action == null && peer == null && !starting) {
            val preferences = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
            armed = preferences.getBoolean(ARMED_KEY, false)
            if (armed) startArmedMode()
            val familyId = preferences.getString(FAMILY_ID_KEY, null)
            val sessionId = preferences.getString(SESSION_ID_KEY, null)
            if (armed && !familyId.isNullOrBlank() && !sessionId.isNullOrBlank()) {
                pendingSessionFamilyId = familyId
                pendingSessionId = sessionId
                startSession(familyId, sessionId)
            } else if (!armed && !familyId.isNullOrBlank() && !sessionId.isNullOrBlank()) {
                startSession(familyId, sessionId)
            }
        }
        // Keep the consented, notification-backed listener alive across OEM
        // process reclamation. Explicit STOP/DISARM above are the only paths
        // that intentionally make the service non-sticky.
        return START_STICKY
    }

    /**
     * Keep the consented microphone path prewarmed while armed. Redmi's
     * AudioRecord/WebRTC implementation can crash when a locked-screen
     * session opens and closes the native recorder repeatedly. The visible
     * foreground notification and the child's persistent consent remain the
     * required guard for this path.
     */
    private fun startArmedMode() {
        if (!armed || peer != null || starting) return
        if (!getSharedPreferences("child_privacy", MODE_PRIVATE)
                .getBoolean("intercom_consent", false)
        ) {
            Log.w(TAG, "AUDIO_MONITOR_ARM_SKIPPED consent_missing")
            armed = false
            getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                .putBoolean(ARMED_KEY, false)
                .apply()
            stopSelf()
            return
        }
        if (!hasMicrophonePermission()) {
            Log.w(TAG, "AUDIO_MONITOR_ARM_SKIPPED microphone_permission_missing")
            armed = false
            getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                .putBoolean(ARMED_KEY, false)
                .apply()
            stopSelf()
            return
        }
        val foregroundStarted = runCatching {
            startMicrophoneForeground("Interkom gotowy przy wygaszonym ekranie")
        }.onFailure {
            Log.e(TAG, "AUDIO_MONITOR_ARM_FOREGROUND_FAILED", it)
        }.isSuccess
        if (!foregroundStarted) {
            stopSelf()
            return
        }
        if (armedListener != null) return
        scope.launch {
            runCatching {
                val repository = pl.familylocator.shared.FirebaseRepository()
                repository.ensureSignedIn()
                val familyId = repository.currentFamilyId()
                    ?: error("Brak rodziny dla uzbrojonego interkomu")
                val childUid = FirebaseAuth.getInstance().currentUser?.uid
                    ?: error("Brak UID telefonu dziecka")
                withContext(Dispatchers.Main) {
                    if (!armed || armedListener != null) return@withContext
                    armedListener = FirebaseFirestore.getInstance()
                        .collection("families").document(familyId)
                        .collection("audioSessions")
                        .whereEqualTo("childUid", childUid)
                        .addSnapshotListener { snapshot, error ->
                            if (error != null) {
                                Log.w(TAG, "AUDIO_MONITOR_ARM_LISTENER_FAILED", error)
                                return@addSnapshotListener
                            }
                            if (!armed || peer != null || starting || stopping) return@addSnapshotListener
                            val now = System.currentTimeMillis()
                            val request = snapshot?.documents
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
                            if (request != null && request.id != lastArmedRequestSessionId) {
                                lastArmedRequestSessionId = request.id
                                Log.i(TAG, "AUDIO_MONITOR_ARM_REQUEST session=${request.id}")
                                startSession(familyId, request.id)
                            }
                        }
                    Log.i(TAG, "AUDIO_MONITOR_ARMED family=$familyId")
                }
            }.onFailure {
                Log.w(TAG, "AUDIO_MONITOR_ARM_SETUP_FAILED", it)
                mainHandler.postDelayed({
                    if (armed && armedListener == null && peer == null) startArmedMode()
                }, ARM_RETRY_MILLIS)
            }
        }
    }

    private fun disarm() {
        armed = false
        getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
            .putBoolean(ARMED_KEY, false)
            .commit()
        armedListener?.remove()
        armedListener = null
        lastArmedRequestSessionId = null
        stopSession()
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun usesSessionOnlyCapture(): Boolean =
        Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q &&
            Build.MODEL.equals("5028Y_EEA", ignoreCase = true)

    private fun prewarmAudioInput() {
        if (!hasMicrophonePermission()) return
        // A still-running armed anchor is the preferred path on Redmi. Do
        // this check before attempting to initialise another recorder: MIUI
        // rejects a second AudioRecord while the existing one is still
        // delivering samples, and reports a misleading permission error.
        if (audioAnchorPeer != null && audioTrack != null && captureIsAlive()) {
            // The anchor owns the native recorder for the lifetime of the
            // consented service. Its track can remain enabled while WebRTC's
            // asynchronous state callback briefly reports STOPPED.
            audioTrack?.setEnabled(true)
            audioPrewarmed = true
            audioRecordStarted = true
            audioRecordFailed = false
            Log.i(TAG, "AUDIO_MONITOR_PREWARM_REUSED_ARMED_ANCHOR")
            retryPendingSessionIfReady()
            return
        }
        if (captureIsAlive()) {
            Log.i(TAG, "AUDIO_MONITOR_PREWARM_REUSED_ACTIVE_CAPTURE")
            retryPendingSessionIfReady()
            return
        }
        if (audioPrewarmed && audioRecordStarted) {
            retryPendingSessionIfReady()
            return
        }
        val powerManager = getSystemService(PowerManager::class.java)
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        Log.i(
            TAG,
            "AUDIO_MONITOR_PREWARM_STATE interactive=${powerManager?.isInteractive == true} " +
                "keyguard=${keyguardManager?.isKeyguardLocked == true}"
        )
        runCatching {
            configureAudioInput()
            val module = ensureAudioDeviceModule()
            // Keep the recorder prewarmed, but do not call requestStartRecording()
            // here. That client-owned flag can outlive the last WebRTC sender and
            // race nativeDataIsRecorded() during teardown on this WebRTC build.
            // The foreground service remains alive; an actual peer sender owns
            // recording for the active session.
            val initialized = module.prewarmRecording()
            val ready = initialized
            audioPrewarmed = ready
            if (ready) {
                audioRecordStarted = true
                if (armed) {
                    runCatching { ensureArmedAudioAnchor() }
                        .onFailure { Log.w(TAG, "AUDIO_MONITOR_AUDIO_ANCHOR_INIT_FAILED", it) }
                }
                Log.i(TAG, "AUDIO_MONITOR_PREWARM_STARTED")
                updateNotification("Interkom gotowy — mikrofon uruchomiony na żądanie")
                retryPendingSessionIfReady()
            } else {
                Log.w(TAG, "AUDIO_MONITOR_PREWARM_FAILED")
                updateNotification("Interkom oczekuje na dostęp Androida do mikrofonu")
            }
        }.onFailure {
            Log.w(TAG, "AUDIO_MONITOR_PREWARM_EXCEPTION", it)
            updateNotification("Interkom oczekuje na dostęp Androida do mikrofonu")
        }
    }

    private fun scheduleSessionRetry(familyId: String, sessionId: String) {
        pendingSessionFamilyId = familyId
        pendingSessionId = sessionId
        if (micRetrySessionId != sessionId) {
            micRetrySessionId = sessionId
            micRetryAttempts = 0
        }
        val retryKey = "$familyId/$sessionId"
        if (pendingSessionRetryKey == retryKey) return
        if (micRetryAttempts >= MAX_MIC_RETRY_ATTEMPTS) {
            Log.w(TAG, "AUDIO_MONITOR_SESSION_RETRY_LIMIT session=$sessionId")
            return
        }
        val powerManager = getSystemService(PowerManager::class.java)
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        if (powerManager?.isInteractive != true || keyguardManager?.isKeyguardLocked == true) {
            // Keep the request instead of dropping it. Android may refuse a
            // fresh AudioRecord while the keyguard is active, but the
            // USER_PRESENT callback will retry the exact same session after
            // the user unlocks the phone.
            Log.w(TAG, "AUDIO_MONITOR_SESSION_RETRY_PENDING_LOCKED session=$sessionId")
            updateNotification("Interkom oczekuje na dostęp Androida do mikrofonu")
            return
        }
        micRetryAttempts += 1
        pendingSessionRetryKey = retryKey
        mainHandler.postDelayed({
            if (pendingSessionRetryKey == retryKey) pendingSessionRetryKey = null
            if (armed && peer == null && !starting && !stopping) {
                startSession(familyId, sessionId)
            }
        }, MIC_RETRY_MILLIS)
    }

    private fun retryPendingSessionIfReady() {
        val familyId = pendingSessionFamilyId ?: return
        val sessionId = pendingSessionId ?: return
        if (!armed || peer != null || starting || stopping) return
        val powerManager = getSystemService(PowerManager::class.java)
        val keyguardManager = getSystemService(KeyguardManager::class.java)
        if (powerManager?.isInteractive != true || keyguardManager?.isKeyguardLocked == true) return
        pendingSessionRetryKey = null
        Log.i(TAG, "AUDIO_MONITOR_PENDING_SESSION_RETRY session=$sessionId")
        startSession(familyId, sessionId)
    }

    private fun ensureAudioDeviceModule(): JavaAudioDeviceModule {
        audioDeviceModule?.let { return it }
        if (!peerFactoryInitialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(this)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            peerFactoryInitialized = true
        }
        val module = JavaAudioDeviceModule.builder(this)
            // Keep the child side on the raw microphone path. The parent owns
            // communication routing; phone-call mode can be rejected by MIUI
            // when the screen is locked.
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(error: String) {
                    Log.e(TAG, "AUDIO_MONITOR_RECORD_INIT_FAILED $error")
                    reportAudioRecordError(error)
                }

                override fun onWebRtcAudioRecordStartError(
                    errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                    error: String
                ) {
                    Log.e(TAG, "AUDIO_MONITOR_RECORD_START_FAILED code=$errorCode $error")
                    reportAudioRecordError("$errorCode: $error")
                }

                override fun onWebRtcAudioRecordError(error: String) {
                    Log.e(TAG, "AUDIO_MONITOR_RECORD_FAILED $error")
                    reportAudioRecordError(error)
                }
            })
            .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                override fun onWebRtcAudioRecordStart() {
                    audioRecordStarted = true
                    Log.i(TAG, "AUDIO_MONITOR_RECORD_STARTED")
                    if (iceConnected) markIntercomActive()
                }

                override fun onWebRtcAudioRecordStop() {
                    audioRecordStarted = false
                    audioPrewarmed = false
                    Log.i(TAG, "AUDIO_MONITOR_RECORD_STOPPED")
                }
            })
            .setSamplesReadyCallback { samples ->
                logSamples("capture", samples.data)
            }
            .createAudioDeviceModule()
        audioDeviceModule = module
        // Do not pin a physical input id. Let Android select the active built-in
        // microphone so the same prewarmed path is reused after screen lock.
        Log.i(TAG, "AUDIO_MONITOR_INPUT_DEVICE policy=communication_default")
        return module
    }

    private fun reportAudioRecordError(reason: String) {
        if (captureIsAlive()) {
            Log.w(TAG, "AUDIO_MONITOR_RECORD_ERROR_IGNORED_ACTIVE_CAPTURE $reason")
            return
        }
        audioPrewarmed = false
        // A failed prewarm is recoverable: the service remains armed and will
        // retry when Android grants microphone access again. Only an active
        // parent session is reported as unavailable.
        if (peer == null && !starting) {
            Log.w(TAG, "AUDIO_MONITOR_PREWARM_RECORD_UNAVAILABLE $reason")
            return
        }
        markMicrophoneUnavailable(reason)
    }

    private fun startSession(familyId: String, sessionId: String) {
        if (peer != null || starting || stopping) return
        pendingSessionFamilyId = familyId
        pendingSessionId = sessionId
        starting = true
        val privacy = getSharedPreferences("child_privacy", MODE_PRIVATE)
        if (!privacy.getBoolean("intercom_consent", false)) {
            Log.w(TAG, "AUDIO_MONITOR_DECLINED consent_missing")
            starting = false
            stopSelf()
            return
        }
        if (!hasMicrophonePermission()) {
            Log.w(TAG, "AUDIO_MONITOR_DECLINED microphone_permission_missing")
            starting = false
            stopSelf()
            return
        }
        // The child sees the request and can stop it. Android may restrict
        // background activity starts; never dismiss the device keyguard.
        runCatching {
            startActivity(Intent(this, IntercomWakeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
        }.onFailure { Log.w(TAG, "AUDIO_MONITOR_WAKE_ACTIVITY_FAILED", it) }
        val foregroundStarted = runCatching {
            startMicrophoneForeground("Łączenie interkomu…")
        }.onFailure {
            Log.e(TAG, "AUDIO_MONITOR_START_FOREGROUND_FAILED", it)
        }.isSuccess
        if (!foregroundStarted) {
            starting = false
            stopSelf()
            return
        }
        acquireWakeLock()
        if (usesSessionOnlyCapture()) {
            // Android 10 on the Alcatel 5028Y opens two native AudioRecord
            // sessions when the prewarmed recorder is followed by addTrack().
            // Let the session peer own the only recorder on this device.
            Log.i(TAG, "AUDIO_MONITOR_SESSION_ONLY_CAPTURE session=$sessionId")
        } else {
            // Keep the consented prewarmed recorder on devices that support
            // that path; do not open a second recorder after it has stopped.
            prewarmAudioInput()
            if (!audioPrewarmed || !audioRecordStarted) {
                Log.w(TAG, "AUDIO_MONITOR_SESSION_WAITING_FOR_MIC session=$sessionId")
                updateNotification("Interkom oczekuje na dostęp Androida do mikrofonu")
                starting = false
                releaseWakeLock()
                scheduleSessionRetry(familyId, sessionId)
                return
            }
        }
        scope.launch {
            try {
                pl.familylocator.shared.FirebaseRepository().ensureSignedIn()
                sessionRef = FirebaseFirestore.getInstance()
                    .collection("families").document(familyId)
                    .collection("audioSessions").document(sessionId)
                withContext(Dispatchers.Main) {
                    initializePeer(familyId, sessionId)
                }
            } catch (error: Throwable) {
                Log.e(TAG, "AUDIO_MONITOR_START_FAILED", error)
                starting = false
                if (armed) {
                    scheduleSessionRetry(familyId, sessionId)
                } else {
                    stopSelf()
                }
            }
        }
    }

    private fun initializePeer(familyId: String, sessionId: String) {
        activeSessionFamilyId = familyId
        activeSessionId = sessionId
        lastOfferDescription = null
        answerCreated = false
        remoteOfferSet = false
        pendingParentCandidates.clear()
        seenParentCandidateKeys.clear()
        audioRecordStarted = audioPrewarmed
        audioRecordFailed = false
        iceConnected = false
        configureAudioInput()
        ensureAudioDeviceModule()
        if (factory == null) {
            factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioDeviceModule)
                .createPeerConnectionFactory()
        }
        val configuration = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
            )
        )
        // Keep host/TCP candidates available for the child's hotspot and
        // cellular networks. Trickle ICE remains enabled through Firestore.
        configuration.iceTransportsType = PeerConnection.IceTransportsType.ALL
        configuration.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
        configuration.candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.ALL
        configuration.networkPreference = PeerConnection.AdapterType.WIFI
        configuration.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        configuration.iceCandidatePoolSize = 4
        configuration.disableIPv6OnWifi = true
        configuration.enableIceGatheringOnAnyAddressPorts = true
        peer = factory?.createPeerConnection(configuration, observer) ?: error("Nie można utworzyć połączenia WebRTC")
        pendingSessionFamilyId = null
        pendingSessionId = null
        pendingSessionRetryKey = null
        val captureConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
        }
        if (audioSource == null) {
            audioSource = factory?.createAudioSource(captureConstraints)
        }
        // Reuse the armed anchor track for the short-lived peer. Creating a
        // second native AudioTrack from the same AudioSource starts another
        // AudioEncoder on Redmi; closing that peer can then crash the native
        // encoder even though the armed anchor is still alive.
        ensureArmedAudioAnchor()
        audioTrack?.setEnabled(true)
        audioTrack?.let { peer?.addTrack(it) }
        if (audioTrack == null) error("Nie udało się otworzyć toru mikrofonu")
        updateNotification("Mikrofon otwarty — łączenie interkomu…")
        Log.i(TAG, "AUDIO_MONITOR_MIC_CAPTURE_READY session=$sessionId")
        sessionListener = sessionRef?.addSnapshotListener { snapshot, error ->
            Log.i(TAG, "AUDIO_MONITOR_CHILD_SESSION_SNAPSHOT elapsed=${android.os.SystemClock.elapsedRealtime()} cache=${snapshot?.metadata?.isFromCache} pending=${snapshot?.metadata?.hasPendingWrites()}")
            if (error != null) {
                Log.e(TAG, "AUDIO_MONITOR_SESSION_FAILED", error)
                return@addSnapshotListener
            }
            val offer = snapshot?.getString("offerSdp")
            val status = snapshot?.getString("status")
            if (status == "STOPPED") stopSession()
            consumeParentCandidates(snapshot?.get("parentCandidates"))
            if (!offer.isNullOrBlank() && offer != lastOfferDescription) {
                lastOfferDescription = offer
                answerCreated = true
                // createAnswer dopiero po zakończeniu setRemoteDescription.
                // Wywołanie obu operacji od razu powodowało wyścig i pusty tor RTP.
                peer?.setRemoteDescription(object : SdpObserver {
                    override fun onCreateSuccess(description: SessionDescription) = Unit
                    override fun onSetSuccess() {
                        remoteOfferSet = true
                        flushPendingParentCandidates()
                        Log.i(TAG, "AUDIO_MONITOR_SDP_SET remote_offer")
                        peer?.createAnswer(answerObserver, MediaConstraints())
                    }
                    override fun onCreateFailure(error: String) {
                        Log.e(TAG, "AUDIO_MONITOR_SDP_CREATE_FAILED remote_offer $error")
                    }
                    override fun onSetFailure(error: String) {
                        Log.e(TAG, "AUDIO_MONITOR_SDP_SET_FAILED remote_offer $error")
                    }
                }, SessionDescription(SessionDescription.Type.OFFER, offer))
            }
        }
        parentCandidatesListener = sessionRef?.collection("parentCandidates")?.addSnapshotListener { snapshot, _ ->
            snapshot?.documentChanges?.forEach { change ->
                val data = change.document.data
                val candidate = data["candidate"] as? String ?: return@forEach
                val sdpMid = data["sdpMid"] as? String ?: ""
                val sdpMLineIndex = (data["sdpMLineIndex"] as? Number)?.toInt() ?: return@forEach
                acceptParentCandidate(candidate, sdpMid, sdpMLineIndex)
            }
        }
        sessionRef?.set(mapOf("status" to "ACCEPTED"), com.google.firebase.firestore.SetOptions.merge())
        mainHandler.removeCallbacks(sessionTimeout)
        mainHandler.postDelayed(sessionTimeout, SESSION_TIMEOUT_MILLIS)
        starting = false
        Log.i(TAG, "AUDIO_MONITOR_READY session=$sessionId")
    }

    private val answerObserver = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) {
            peer?.setLocalDescription(simpleSdpObserver("local_answer"), description)
            sessionRef?.set(
                mapOf(
                    // The parent owns the user-facing ACTIVE state once ICE
                    // and playback are confirmed. Writing CONNECTING here can
                    // race that ACTIVE write and make a working session look
                    // stuck in the UI.
                    "answerSdp" to description.description,
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
        }
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String) { Log.e(TAG, "AUDIO_MONITOR_ANSWER_FAILED $error") }
        override fun onSetFailure(error: String) { Log.e(TAG, "AUDIO_MONITOR_ANSWER_SET_FAILED $error") }
    }

    private fun flushPendingParentCandidates() {
        if (!remoteOfferSet || pendingParentCandidates.isEmpty()) return
        pendingParentCandidates.forEach { peer?.addIceCandidate(it) }
        Log.d(TAG, "AUDIO_MONITOR_PARENT_CANDIDATES_FLUSHED count=${pendingParentCandidates.size}")
        pendingParentCandidates.clear()
    }

    private fun consumeParentCandidates(value: Any?) {
        val candidates = value as? List<*> ?: return
        candidates.forEach { item ->
            val data = item as? Map<*, *> ?: return@forEach
            val candidate = data["candidate"] as? String ?: return@forEach
            val sdpMid = data["sdpMid"] as? String ?: ""
            val sdpMLineIndex = (data["sdpMLineIndex"] as? Number)?.toInt() ?: return@forEach
            acceptParentCandidate(candidate, sdpMid, sdpMLineIndex)
        }
    }

    private fun acceptParentCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        val key = "$sdpMid|$sdpMLineIndex|$candidate"
        if (!seenParentCandidateKeys.add(key)) return
        val remoteCandidate = IceCandidate(sdpMid, sdpMLineIndex, candidate)
        if (remoteOfferSet) {
            peer?.addIceCandidate(remoteCandidate)
        } else {
            pendingParentCandidates += remoteCandidate
            Log.d(TAG, "AUDIO_MONITOR_PARENT_CANDIDATE_QUEUED")
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            Log.d(TAG, "AUDIO_MONITOR_CHILD_CANDIDATE mid=${candidate.sdpMid}")
            val candidateData = mapOf(
                "candidate" to candidate.sdp,
                "sdpMid" to (candidate.sdpMid ?: ""),
                "sdpMLineIndex" to candidate.sdpMLineIndex
            )
            sessionRef?.collection("childCandidates")?.add(candidateData)
                ?.addOnFailureListener { error ->
                    Log.e(TAG, "AUDIO_MONITOR_CHILD_CANDIDATE_WRITE_FAILED", error)
                }
            sessionRef?.set(
                mapOf("childCandidates" to com.google.firebase.firestore.FieldValue.arrayUnion(candidateData)),
                com.google.firebase.firestore.SetOptions.merge()
            )?.addOnFailureListener { error ->
                Log.e(TAG, "AUDIO_MONITOR_CHILD_CANDIDATE_ARRAY_WRITE_FAILED", error)
            }
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "AUDIO_MONITOR_ICE $state")
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    mainHandler.removeCallbacks(disconnectedTimeout)
                    iceConnected = true
                    if (audioRecordFailed) {
                        updateNotification("Interkom niedostępny — Android nie udostępnił mikrofonu")
                    } else if (audioRecordStarted) {
                        markIntercomActive()
                    } else {
                        updateNotification("Interkom połączony — oczekuję na mikrofon Androida")
                    }
                }
                PeerConnection.IceConnectionState.FAILED -> {
                    mainHandler.removeCallbacks(disconnectedTimeout)
                    updateNotification("Interkom niedostępny — brak połączenia sieciowego")
                    stopSession(pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED)
                }
                PeerConnection.IceConnectionState.CLOSED -> {
                    mainHandler.removeCallbacks(disconnectedTimeout)
                    updateNotification("Interkom rozłączony")
                    stopSession()
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> {
                    iceConnected = false
                    mainHandler.removeCallbacks(disconnectedTimeout)
                    mainHandler.postDelayed(disconnectedTimeout, ICE_DISCONNECT_GRACE_MILLIS)
                }
                else -> Unit
            }
        }
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            Log.d(TAG, "AUDIO_MONITOR_CHILD_GATHERING $state")
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: org.webrtc.RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) = Unit
    }

    private fun simpleSdpObserver(label: String) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() {
            Log.i(TAG, "AUDIO_MONITOR_SDP_SET $label")
        }
        override fun onCreateFailure(error: String) {
            Log.e(TAG, "AUDIO_MONITOR_SDP_CREATE_FAILED $label $error")
        }
        override fun onSetFailure(error: String) {
            Log.e(TAG, "AUDIO_MONITOR_SDP_SET_FAILED $label $error")
        }
    }

    private var lastSampleLogAt = 0L

    private fun logSamples(kind: String, data: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (kind == "capture") {
            lastCaptureSampleAt = now
            // A sample is stronger evidence than the asynchronous state
            // callback. Restore the ready flags when the armed anchor keeps
            // delivering audio after a peer is closed.
            audioPrewarmed = true
            audioRecordStarted = true
            audioRecordFailed = false
        }
        if (now - lastSampleLogAt < 2000L) return
        lastSampleLogAt = now
        val nonZero = data.count { it.toInt() != 0 }
        Log.i(TAG, "AUDIO_MONITOR_SAMPLES $kind bytes=${data.size} nonZero=$nonZero")
    }

    private fun captureIsAlive(): Boolean {
        val recent = lastCaptureSampleAt > 0L &&
            SystemClock.elapsedRealtime() - lastCaptureSampleAt <= AUDIO_CAPTURE_HEARTBEAT_MILLIS
        if (recent) {
            audioPrewarmed = true
            audioRecordStarted = true
        }
        return recent
    }

    private fun markIntercomActive() {
        mainHandler.removeCallbacks(sessionTimeout)
        sessionRef?.set(
            mapOf(
                "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_ACTIVE,
                "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
            ),
            com.google.firebase.firestore.SetOptions.merge()
        )
        updateNotification("Interkom aktywny — mikrofon działa")
    }

    private fun markMicrophoneUnavailable(reason: String) {
        if (audioRecordFailed) return
        audioRecordFailed = true
        Log.e(TAG, "AUDIO_MONITOR_MIC_UNAVAILABLE $reason")
        mainHandler.post {
            if (stopping) return@post
            mainHandler.removeCallbacks(sessionTimeout)
            sessionRef?.set(
                mapOf(
                    "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED,
                    "errorCode" to "MICROPHONE_UNAVAILABLE",
                    "errorMessage" to reason,
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
            updateNotification("Interkom niedostępny — Android nie udostępnił mikrofonu")
            stopSession(pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED)
        }
    }

    /** Release AudioRecord/WebRTC immediately; stopSelf alone can leave the mic session alive. */
    private fun stopSession(finalStatus: String = pl.familylocator.shared.AudioMonitorProtocol.STATUS_STOPPED) {
        if (stopping) return
        stopping = true
        // ICE callbacks run on WebRTC's signaling thread. Disposing the
        // factory/audio module there races that thread and can abort the whole
        // process with "pthread_mutex_lock called on a destroyed mutex".
        mainHandler.post {
            sessionListener?.remove()
            sessionListener = null
            parentCandidatesListener?.remove()
            parentCandidatesListener = null
            pendingParentCandidates.clear()
            seenParentCandidateKeys.clear()
            remoteOfferSet = false
            mainHandler.removeCallbacks(sessionTimeout)
            mainHandler.removeCallbacks(disconnectedTimeout)
            pendingSessionFamilyId = null
            pendingSessionId = null
            pendingSessionRetryKey = null
            micRetrySessionId = null
            micRetryAttempts = 0
            audioRecordFailed = false
            iceConnected = false
            sessionRef?.set(
                mapOf(
                    "status" to finalStatus,
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
            val peerToClose = peer
            peer = null
            // Keep capture alive until the peer has stopped its encoder.
            // Stopping AudioRecord or removing the sender while the encoder
            // is running can crash this WebRTC build on Redmi 10.
            mainHandler.postDelayed({
                runCatching { peerToClose?.close() }
                    .onFailure { Log.w(TAG, "AUDIO_MONITOR_SESSION_PEER_CLOSE_FAILED", it) }
                runCatching { peerToClose?.dispose() }
                    .onFailure { Log.w(TAG, "AUDIO_MONITOR_SESSION_PEER_DISPOSE_FAILED", it) }
                Log.i(TAG, "AUDIO_MONITOR_SESSION_PEER_DISPOSED")
                // Give the native peer another short window to settle before
                // the armed anchor is reused for the next request.
                mainHandler.postDelayed({
                    audioTrack?.setEnabled(false)
                    runCatching { audioDeviceModule?.requestStopRecording() }
                        .onFailure { Log.w(TAG, "AUDIO_MONITOR_RECORD_STOP_REQUEST_FAILED", it) }
                    releaseAudioResources()

                    getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                        .remove(FAMILY_ID_KEY)
                        .remove(SESSION_ID_KEY)
                        .commit()

                    // Crucial for MIUI/HyperOS MediaTek AudioFlinger HAL:
                    // Wait 500ms after releasing native AudioRecord before re-arming/prewarming,
                    // otherwise AudioFlinger rejects createRecord with status -1.
                    mainHandler.postDelayed({
                        stopping = false
                        if (armed) {
                            getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                                .putBoolean(ARMED_KEY, true)
                                .commit()
                            startMicrophoneForeground("Interkom gotowy przy wygaszonym ekranie")
                            val queued = queuedDuringStop
                            queuedDuringStop = null
                            if (queued != null) {
                                Log.i(TAG, "AUDIO_MONITOR_STARTING_QUEUED_SESSION session=${queued.second}")
                                startSession(queued.first, queued.second)
                            } else {
                                startArmedMode()
                            }
                        } else {
                            queuedDuringStop = null
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }, 500L)
                }, SESSION_PEER_CLOSE_DELAY_MILLIS)
            }, CLEANUP_DELAY_MILLIS)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:intercom")
            .apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MILLIS)
            }
        mainHandler.removeCallbacks(wakeLockRenewal)
        mainHandler.postDelayed(wakeLockRenewal, WAKE_LOCK_RENEW_MILLIS)
    }

    private fun releaseWakeLock() {
        mainHandler.removeCallbacks(wakeLockRenewal)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private val wakeLockRenewal = object : Runnable {
        override fun run() {
            if (peer == null) {
                releaseWakeLock()
                return
            }
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            acquireWakeLock()
        }
    }

    private fun releaseAudioResources() {
        // Keep the armed WebRTC factory and AudioDeviceModule alive across sessions.
        // Calling factory.dispose() and adm.release() while AudioRecordJava thread
        // is closing in background causes native crashes in libjingle:
        // 'pthread_mutex_lock called on a destroyed mutex' or 'nativeNotifyConnectionTypeChanged'
        audioAnchorPeer?.close()
        audioAnchorPeer = null
        sessionAudioTrack?.dispose()
        sessionAudioTrack = null
        audioTrack?.setEnabled(false)
        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null
        // Do NOT dispose factory or audioDeviceModule between intercom sessions.
        // They are reusable and must outlive background audio worker threads.
        audioPrewarmed = false
        audioRecordStarted = false
        lastCaptureSampleAt = 0L
        restoreAudioInput()
        releaseWakeLock()
    }

    /**
     * Attach the local track to a short-lived session only. There is no
     * permanent capture anchor while the intercom is merely armed.
     */
    private fun ensureAudioAnchor() {
        if (!armed || audioAnchorPeer != null) return
        val currentFactory = factory ?: return
        val currentTrack = audioTrack ?: return
        val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
            iceTransportsType = PeerConnection.IceTransportsType.NONE
        }
        audioAnchorPeer = currentFactory.createPeerConnection(
            configuration,
            audioAnchorObserver
        )?.also { anchor ->
            currentTrack.setEnabled(true)
            anchor.addTrack(currentTrack)
            Log.i(TAG, "AUDIO_MONITOR_AUDIO_ANCHOR_READY")
        }
    }

    /**
     * Build the consented capture track during the initial armed state, not
     * only after the first remote session has already finished.
     */
    private fun ensureArmedAudioAnchor() {
        if (!armed || audioAnchorPeer != null) return
        if (factory == null) {
            factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(audioDeviceModule ?: ensureAudioDeviceModule())
                .createPeerConnectionFactory()
        }
        val currentFactory = factory ?: return
        val captureConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "false"))
        }
        if (audioSource == null) {
            audioSource = currentFactory.createAudioSource(captureConstraints)
        }
        if (audioTrack == null) {
            audioTrack = currentFactory.createAudioTrack("child-microphone-anchor", audioSource)
        }
        audioTrack?.setEnabled(true)
    }

    private val audioAnchorObserver = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(
            receiver: org.webrtc.RtpReceiver,
            mediaStreams: Array<out org.webrtc.MediaStream>
        ) = Unit
    }

    private fun configureAudioInput() {
        if (audioInputConfigured) return
        val manager = getSystemService(AudioManager::class.java) ?: return
        audioManager = manager
        previousAudioMode = manager.mode
        previousMicrophoneMute = manager.isMicrophoneMute
        runCatching {
            manager.mode = AudioManager.MODE_NORMAL
            manager.isMicrophoneMute = false
            audioInputConfigured = true
            Log.i(TAG, "AUDIO_MONITOR_AUDIO_MODE mode=${manager.mode} micMuted=${manager.isMicrophoneMute}")
        }.onFailure {
            Log.w(TAG, "AUDIO_MONITOR_AUDIO_MODE_FAILED", it)
        }
    }

    private fun restoreAudioInput() {
        val manager = audioManager ?: return
        runCatching {
            previousMicrophoneMute?.let { manager.isMicrophoneMute = it }
            previousAudioMode?.let { manager.mode = it }
        }.onFailure {
            Log.w(TAG, "AUDIO_MONITOR_AUDIO_MODE_RESTORE_FAILED", it)
        }
        audioManager = null
        previousAudioMode = null
        previousMicrophoneMute = null
        audioInputConfigured = false
    }

    private fun notification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Family Locator")
            .setContentText(text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    private fun startMicrophoneForeground(text: String) {
        // The service is armed while the child app is visible. Repeating
        // startForeground() from a Firestore/background callback makes
        // Android 11 treat the microphone as a new background start and
        // reject AudioRecord, even though the service is already foreground.
        // Reuse the existing microphone FGS and only refresh its notification.
        if (microphoneForegroundStarted) {
            updateNotification(text)
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification(text),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification(text))
        }
        microphoneForegroundStarted = true
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(text))
    }

    override fun onCreate() {
        super.onCreate()
        armed = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
            .getBoolean(ARMED_KEY, false)
        registerReceiver(
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Jawny nasłuch", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onDestroy() {
        val shouldRearm = getSharedPreferences(SESSION_PREFS, MODE_PRIVATE)
            .getBoolean(ARMED_KEY, false) &&
            getSharedPreferences("child_privacy", MODE_PRIVATE)
                .getBoolean("intercom_consent", false) &&
            hasMicrophonePermission()
        microphoneForegroundStarted = false
        if (!stopping) {
            stopping = true
            sessionListener?.remove()
            parentCandidatesListener?.remove()
            sessionRef?.set(mapOf("status" to "STOPPED"), com.google.firebase.firestore.SetOptions.merge())
            peer?.senders?.forEach { sender ->
                runCatching { sender.setTrack(null, false) }
            }
            peer?.close()
            peer = null
        }
        pendingParentCandidates.clear()
        seenParentCandidateKeys.clear()
        remoteOfferSet = false
        armedListener?.remove()
        armedListener = null
        // Do not silently revoke the child's durable consent when Android or
        // an OEM reclaims the service.  Explicit DISARM clears ARMED_KEY and
        // therefore remains the only path that prevents this restart.  Keep
        // the in-memory flag false during teardown so releaseAudioResources()
        // fully closes native WebRTC objects before the replacement service
        // starts; the durable flag above carries the consent across restart.
        armed = false
        if (shouldRearm) {
            getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                .putBoolean(ARMED_KEY, true)
                .commit()
        }
        runCatching { unregisterReceiver(screenStateReceiver) }
        releaseAudioResources()
        releaseWakeLock()
        mainHandler.removeCallbacksAndMessages(null)
        scope.coroutineContext.cancel()
        if (shouldRearm) {
            runCatching {
                ContextCompat.startForegroundService(
                    applicationContext,
                    Intent(applicationContext, AudioMonitorService::class.java)
                        .setAction(ACTION_ARM)
                )
            }.onFailure {
                Log.w(TAG, "AUDIO_MONITOR_DESTROY_REARM_FAILED", it)
            }
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the armed flag durable. START_STICKY normally recreates the
        // service, while this explicit re-arm also helps OEMs that remove the
        // task without immediately restarting the service.
        if (armed && hasMicrophonePermission()) {
            getSharedPreferences(SESSION_PREFS, MODE_PRIVATE).edit()
                .putBoolean(ARMED_KEY, true)
                .commit()
            runCatching {
                ContextCompat.startForegroundService(
                    applicationContext,
                    Intent(applicationContext, AudioMonitorService::class.java)
                        .setAction(ACTION_ARM)
                )
            }.onFailure {
                Log.w(TAG, "AUDIO_MONITOR_TASK_REMOVED_REARM_FAILED", it)
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "FamilyLocatorAudio"
        private const val CHANNEL_ID = "audio_monitor"
        private const val NOTIFICATION_ID = 2101
        const val ACTION_ARM = "pl.familylocator.child.audio.ARM"
        const val ACTION_DISARM = "pl.familylocator.child.audio.DISARM"
        const val ACTION_START = "pl.familylocator.child.audio.START"
        const val ACTION_STOP = "pl.familylocator.child.audio.STOP"
        const val EXTRA_FAMILY_ID = "familyId"
        const val EXTRA_SESSION_ID = "sessionId"
        private const val SESSION_PREFS = "audio_monitor_session"
        private const val CHILD_RUNTIME_PREFS = "child_runtime"
        private const val CHILD_FAMILY_ID_KEY = "familyId"
        private const val FAMILY_ID_KEY = "familyId"
        private const val SESSION_ID_KEY = "sessionId"
        private const val ARMED_KEY = "armed"
        private const val CLEANUP_DELAY_MILLIS = 1_000L
        private const val SESSION_PEER_CLOSE_DELAY_MILLIS = 350L
        private const val ICE_DISCONNECT_GRACE_MILLIS = 3_000L
        private const val AUDIO_CAPTURE_HEARTBEAT_MILLIS = 8_000L
        private const val AUDIO_REQUEST_MAX_AGE_MILLIS = 10 * 60 * 1000L
        private const val ARM_RETRY_MILLIS = 15_000L
        private const val MIC_RETRY_MILLIS = 5_000L
        private const val MAX_MIC_RETRY_ATTEMPTS = 12
        private const val SESSION_TIMEOUT_MILLIS = 60_000L
        private const val WAKE_LOCK_TIMEOUT_MILLIS = 15 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MILLIS = 10 * 60 * 1000L
    }
}
