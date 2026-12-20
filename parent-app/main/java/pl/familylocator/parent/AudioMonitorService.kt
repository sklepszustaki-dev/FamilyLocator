package pl.familylocator.parent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.firestore.FirebaseFirestore
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

class AudioMonitorService : Service() {
    private var factory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var peer: PeerConnection? = null
    private var sessionRef: com.google.firebase.firestore.DocumentReference? = null
    private var sessionListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var childCandidatesListener: com.google.firebase.firestore.ListenerRegistration? = null
    private var answerSet = false
    private var remoteAnswerSet = false
    private val pendingChildCandidates = mutableListOf<IceCandidate>()
    private val seenChildCandidateKeys = mutableSetOf<String>()
    private var starting = false
    private var iceRestartInProgress = false
    private var lastOfferDescription: String? = null
    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int? = null
    private var previousSpeakerphoneOn: Boolean? = null
    private var previousBluetoothScoOn: Boolean? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var iceConnected = false
    private var remoteAudioReady = false
    private var iceFailureCount = 0
    private var sessionTimeoutHandler: android.os.Handler? = null
    private val sessionTimeout = Runnable {
        if (peer != null && !remoteAudioReady) {
            Log.w(TAG, "AUDIO_MONITOR_PARENT_TIMEOUT")
            updateNotification("Interkom niedostępny — brak dźwięku dziecka")
            sessionRef?.set(
                mapOf(
                    "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED,
                    "errorCode" to "PARENT_AUDIO_TIMEOUT",
                    "errorMessage" to "Nie odebrano strumienia audio",
                    "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                ),
                com.google.firebase.firestore.SetOptions.merge()
            )
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_START -> {
                if (peer != null || starting) {
                    Log.w(TAG, "AUDIO_MONITOR_START_IGNORED existing_session")
                    // A duplicate UI/Firestore delivery must not make the
                    // current receive-only session killable when the parent
                    // screen is locked.
                    return START_REDELIVER_INTENT
                }
                val familyId = intent.getStringExtra(EXTRA_FAMILY_ID)
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID)
                if (!familyId.isNullOrBlank() && !sessionId.isNullOrBlank()) {
                    starting = true
                    runCatching {
                        startSession(
                            familyId,
                            sessionId,
                            intent.getStringExtra(EXTRA_OUTPUT_ROUTE) ?: OUTPUT_ROUTE_AUTO
                        )
                    }
                        .onFailure {
                            Log.e(TAG, "AUDIO_MONITOR_START_FAILED", it)
                            starting = false
                            stopSelf()
                        }
                }
            }
        }
        return if (intent?.action == ACTION_START) START_REDELIVER_INTENT else START_NOT_STICKY
    }

    private fun startSession(
        familyId: String,
        sessionId: String,
        outputRoute: String = OUTPUT_ROUTE_AUTO
    ) {
        if (peer != null) return
        remoteAnswerSet = false
        answerSet = false
        iceRestartInProgress = false
        lastOfferDescription = null
        iceFailureCount = 0
        pendingChildCandidates.clear()
        seenChildCandidateKeys.clear()
        iceConnected = false
        remoteAudioReady = false
        sessionTimeoutHandler = android.os.Handler(mainLooper)
        startForeground(NOTIFICATION_ID, notification("Łączenie interkomu…"))
        configureAudioOutput(outputRoute)
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions()
        )
        audioDeviceModule = JavaAudioDeviceModule.builder(this)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setPlaybackSamplesReadyCallback { samples ->
                logSamples("playback", samples.data)
            }
            .createAudioDeviceModule()
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .createPeerConnectionFactory()
        val configuration = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
                PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
            )
        )
        // Keep host/TCP candidates available for the parent's hotspot and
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
        starting = false
        peer?.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        sessionRef = FirebaseFirestore.getInstance()
            .collection("families").document(familyId)
            .collection("audioSessions").document(sessionId)
        peer?.createOffer(offerObserver, MediaConstraints())
        sessionListener = sessionRef?.addSnapshotListener { snapshot, error ->
            if (error != null) {
                Log.e(TAG, "AUDIO_MONITOR_SESSION_FAILED", error)
                return@addSnapshotListener
            }
            val answer = snapshot?.getString("answerSdp")
            val status = snapshot?.getString("status")
            if (status == "STOPPED" || status == pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED) stopSelf()
            consumeChildCandidates(snapshot?.get("childCandidates"))
            if (!answer.isNullOrBlank() && !answerSet) {
                answerSet = true
                peer?.setRemoteDescription(
                    sdpObserver("remote_answer") {
                        remoteAnswerSet = true
                        flushPendingChildCandidates()
                    },
                    SessionDescription(SessionDescription.Type.ANSWER, answer)
                )
            }
        }
        childCandidatesListener = sessionRef?.collection("childCandidates")?.addSnapshotListener { snapshot, _ ->
            snapshot?.documentChanges?.forEach { change ->
                val data = change.document.data
                val candidate = data["candidate"] as? String ?: return@forEach
                val sdpMid = data["sdpMid"] as? String ?: ""
                val sdpMLineIndex = (data["sdpMLineIndex"] as? Number)?.toInt() ?: return@forEach
                acceptChildCandidate(candidate, sdpMid, sdpMLineIndex)
            }
        }
        sessionTimeoutHandler?.postDelayed(sessionTimeout, SESSION_TIMEOUT_MILLIS)
    }

    private val offerObserver = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) {
            lastOfferDescription = description.description
            peer?.setLocalDescription(sdpObserver("local_offer"), description)
            sessionRef?.set(mapOf("offerSdp" to description.description, "status" to "OFFER_SENT"), com.google.firebase.firestore.SetOptions.merge())
        }
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String) { Log.e(TAG, "AUDIO_MONITOR_OFFER_FAILED $error") }
        override fun onSetFailure(error: String) { Log.e(TAG, "AUDIO_MONITOR_OFFER_SET_FAILED $error") }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            Log.d(TAG, "AUDIO_MONITOR_PARENT_CANDIDATE mid=${candidate.sdpMid}")
            val candidateData = mapOf(
                "candidate" to candidate.sdp,
                "sdpMid" to (candidate.sdpMid ?: ""),
                "sdpMLineIndex" to candidate.sdpMLineIndex
            )
            sessionRef?.collection("parentCandidates")?.add(candidateData)
                ?.addOnFailureListener { error ->
                    Log.e(TAG, "AUDIO_MONITOR_PARENT_CANDIDATE_WRITE_FAILED", error)
                }
            sessionRef?.set(
                mapOf("parentCandidates" to com.google.firebase.firestore.FieldValue.arrayUnion(candidateData)),
                com.google.firebase.firestore.SetOptions.merge()
            )?.addOnFailureListener { error ->
                Log.e(TAG, "AUDIO_MONITOR_PARENT_CANDIDATE_ARRAY_WRITE_FAILED", error)
            }
        }
        override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
            val track = transceiver.receiver.track() as? AudioTrack
            track?.setEnabled(true)
            remoteAudioReady = track != null
            Log.i(TAG, "AUDIO_MONITOR_TRACK onTrack enabled=${track?.enabled()}")
            if (iceConnected && remoteAudioReady) markIntercomActive()
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "AUDIO_MONITOR_ICE $state")
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> {
                    iceConnected = true
                    iceFailureCount = 0
                    if (remoteAudioReady) {
                        markIntercomActive()
                    } else {
                        updateNotification("Interkom połączony — oczekuję na dźwięk")
                    }
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> {
                    iceConnected = false
                    sessionRef?.set(
                        mapOf(
                            "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_CONNECTING,
                            "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                        ),
                        com.google.firebase.firestore.SetOptions.merge()
                    )
                    updateNotification("Ponawiam połączenie interkomu…")
                    restartIceNegotiation()
                }
                PeerConnection.IceConnectionState.FAILED -> {
                    iceConnected = false
                    if (iceFailureCount < MAX_ICE_RESTARTS) {
                        iceFailureCount += 1
                        updateNotification("Ponawiam połączenie interkomu…")
                        restartIceNegotiation()
                    } else {
                        sessionRef?.set(
                            mapOf(
                                "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_FAILED,
                                "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                            ),
                            com.google.firebase.firestore.SetOptions.merge()
                        )
                        updateNotification("Interkom niedostępny — brak połączenia sieciowego")
                        stopSelf()
                    }
                }
                PeerConnection.IceConnectionState.CLOSED -> stopSelf()
                else -> Unit
            }
        }
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            Log.d(TAG, "AUDIO_MONITOR_PARENT_GATHERING $state")
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: org.webrtc.MediaStream) = Unit
        override fun onRemoveStream(stream: org.webrtc.MediaStream) = Unit
        override fun onDataChannel(channel: org.webrtc.DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) {
            val track = receiver.track() as? AudioTrack
            track?.setEnabled(true)
            remoteAudioReady = track != null
            Log.i(TAG, "AUDIO_MONITOR_TRACK onAddTrack enabled=${track?.enabled()}")
            if (iceConnected && remoteAudioReady) markIntercomActive()
        }
    }

    private fun markIntercomActive() {
        sessionTimeoutHandler?.removeCallbacks(sessionTimeout)
        sessionRef?.set(
            mapOf(
                "status" to pl.familylocator.shared.AudioMonitorProtocol.STATUS_ACTIVE,
                "updatedAt" to com.google.firebase.firestore.FieldValue.serverTimestamp()
            ),
            com.google.firebase.firestore.SetOptions.merge()
        )
        updateNotification("Interkom aktywny — dźwięk odebrany")
    }

    private fun restartIceNegotiation() {
        if (iceRestartInProgress || peer == null || sessionRef == null) return
        iceRestartInProgress = true
        answerSet = false
        peer?.restartIce()
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
        }
        peer?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                iceRestartInProgress = false
                offerObserver.onCreateSuccess(description)
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(error: String) {
                iceRestartInProgress = false
                Log.e(TAG, "AUDIO_MONITOR_ICE_RESTART_FAILED $error")
            }
            override fun onSetFailure(error: String) {
                iceRestartInProgress = false
                Log.e(TAG, "AUDIO_MONITOR_ICE_RESTART_SET_FAILED $error")
            }
        }, constraints)
    }

    private fun sdpObserver(label: String, onSetSuccessAction: (() -> Unit)? = null) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onSetSuccess() {
            Log.i(TAG, "AUDIO_MONITOR_SDP_SET $label")
            onSetSuccessAction?.invoke()
        }
        override fun onCreateFailure(error: String) {
            Log.e(TAG, "AUDIO_MONITOR_SDP_CREATE_FAILED $label $error")
        }
        override fun onSetFailure(error: String) {
            Log.e(TAG, "AUDIO_MONITOR_SDP_SET_FAILED $label $error")
        }
    }

    private fun flushPendingChildCandidates() {
        if (!remoteAnswerSet || pendingChildCandidates.isEmpty()) return
        pendingChildCandidates.forEach { peer?.addIceCandidate(it) }
        Log.d(TAG, "AUDIO_MONITOR_CHILD_CANDIDATES_FLUSHED count=${pendingChildCandidates.size}")
        pendingChildCandidates.clear()
    }

    private fun consumeChildCandidates(value: Any?) {
        val candidates = value as? List<*> ?: return
        candidates.forEach { item ->
            val data = item as? Map<*, *> ?: return@forEach
            val candidate = data["candidate"] as? String ?: return@forEach
            val sdpMid = data["sdpMid"] as? String ?: ""
            val sdpMLineIndex = (data["sdpMLineIndex"] as? Number)?.toInt() ?: return@forEach
            acceptChildCandidate(candidate, sdpMid, sdpMLineIndex)
        }
    }

    private fun acceptChildCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        val key = "$sdpMid|$sdpMLineIndex|$candidate"
        if (!seenChildCandidateKeys.add(key)) return
        val remoteCandidate = IceCandidate(sdpMid, sdpMLineIndex, candidate)
        if (remoteAnswerSet) {
            peer?.addIceCandidate(remoteCandidate)
        } else {
            pendingChildCandidates += remoteCandidate
            Log.d(TAG, "AUDIO_MONITOR_CHILD_CANDIDATE_QUEUED")
        }
    }

    private var lastSampleLogAt = 0L

    private fun logSamples(kind: String, data: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSampleLogAt < 2000L) return
        lastSampleLogAt = now
        val nonZero = data.count { it.toInt() != 0 }
        Log.i(TAG, "AUDIO_MONITOR_SAMPLES $kind bytes=${data.size} nonZero=$nonZero")
    }

    private fun configureAudioOutput(outputRoute: String) {
        val manager = getSystemService(AudioManager::class.java) ?: return
        audioManager = manager
        previousAudioMode = manager.mode
        previousSpeakerphoneOn = manager.isSpeakerphoneOn
        previousBluetoothScoOn = manager.isBluetoothScoOn
        runCatching {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = manager.availableCommunicationDevices
                val headset = devices.firstOrNull { it.isHeadset() }
                val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                val selected = when (outputRoute) {
                    OUTPUT_ROUTE_HEADPHONES -> headset ?: speaker
                    OUTPUT_ROUTE_SPEAKER -> speaker
                    else -> headset ?: speaker
                }
                selected?.let { manager.setCommunicationDevice(it) }
                Log.i(
                    TAG,
                    "AUDIO_MONITOR_OUTPUT_ROUTE requested=$outputRoute selected=${selected?.type}"
                )
            } else {
                @Suppress("DEPRECATION")
                if (outputRoute == OUTPUT_ROUTE_SPEAKER) {
                    manager.isSpeakerphoneOn = true
                } else {
                    manager.isSpeakerphoneOn = false
                    if (manager.isBluetoothScoAvailableOffCall) {
                        manager.startBluetoothSco()
                        manager.isBluetoothScoOn = true
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setOnAudioFocusChangeListener { }
                    .build()
                manager.requestAudioFocus(request)
                audioFocusRequest = request
            } else {
                @Suppress("DEPRECATION")
                manager.requestAudioFocus(
                    { },
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
            Log.i(
                TAG,
                "AUDIO_MONITOR_OUTPUT_READY mode=${manager.mode} speaker=${manager.isSpeakerphoneOn} " +
                    "route=$outputRoute"
            )
        }.onFailure {
            Log.w(TAG, "AUDIO_MONITOR_OUTPUT_SETUP_FAILED", it)
        }
    }

    private fun releaseAudioOutput() {
        val manager = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(null)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                manager.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            previousBluetoothScoOn?.let {
                if (it) {
                    manager.startBluetoothSco()
                } else {
                    manager.stopBluetoothSco()
                }
                manager.isBluetoothScoOn = it
            }
            previousSpeakerphoneOn?.let {
                @Suppress("DEPRECATION")
                manager.isSpeakerphoneOn = it
            }
            previousAudioMode?.let { manager.mode = it }
        }.onFailure {
            Log.w(TAG, "AUDIO_MONITOR_OUTPUT_RESTORE_FAILED", it)
        }
        audioFocusRequest = null
        previousAudioMode = null
        previousSpeakerphoneOn = null
        previousBluetoothScoOn = null
        audioManager = null
    }

    override fun onDestroy() {
        sessionTimeoutHandler?.removeCallbacksAndMessages(null)
        sessionListener?.remove()
        childCandidatesListener?.remove()
        pendingChildCandidates.clear()
        seenChildCandidateKeys.clear()
        remoteAnswerSet = false
        sessionRef?.set(mapOf("status" to "STOPPED"), com.google.firebase.firestore.SetOptions.merge())
        peer?.close()
        factory?.dispose()
        audioDeviceModule?.release()
        releaseAudioOutput()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Interkom danych", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(text: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Family Locator")
            .setContentText(text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(text))
    }

    companion object {
        private const val TAG = "FamilyLocatorAudio"
        private const val CHANNEL_ID = "audio_monitor_parent"
        private const val NOTIFICATION_ID = 2102
        private const val SESSION_TIMEOUT_MILLIS = 60_000L
        private const val MAX_ICE_RESTARTS = 1
        const val ACTION_START = "pl.familylocator.parent.audio.START"
        const val ACTION_STOP = "pl.familylocator.parent.audio.STOP"
        const val EXTRA_FAMILY_ID = "familyId"
        const val EXTRA_SESSION_ID = "sessionId"
        const val EXTRA_OUTPUT_ROUTE = "outputRoute"
        const val OUTPUT_ROUTE_PREFERENCES = "parent_audio_settings"
        const val OUTPUT_ROUTE_KEY = "intercom_output_route"
        const val OUTPUT_ROUTE_AUTO = "AUTO"
        const val OUTPUT_ROUTE_HEADPHONES = "HEADPHONES"
        const val OUTPUT_ROUTE_SPEAKER = "SPEAKER"
    }

    private fun AudioDeviceInfo.isHeadset(): Boolean = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> true
        else -> false
    }
}
