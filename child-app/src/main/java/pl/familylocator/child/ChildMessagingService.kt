package pl.familylocator.child

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import pl.familylocator.shared.FirebaseRepository

class ChildMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                FirebaseRepository().registerFcmToken(token, "child")
            }
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val command = message.data["command"]
        if (command == "LOCATION_BURST") {
            val locationGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!locationGranted) return
            val durationSeconds = message.data["durationSeconds"]?.toLongOrNull()?.coerceIn(10L, 120L) ?: 40L
            ContextCompat.startForegroundService(
                this,
                android.content.Intent(this, LocationTrackingService::class.java).apply {
                    action = LocationTrackingService.ACTION_REMOTE_BURST
                    putExtra(LocationTrackingService.EXTRA_BURST_DURATION_MILLIS, durationSeconds * 1000L)
                }
            )
            return
        }
        if (command == "CALL_VOLUME") {
            val delta = message.data["delta"]?.toIntOrNull()?.coerceIn(-7, 7) ?: return
            val audioManager = getSystemService(android.media.AudioManager::class.java)
            val min = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                audioManager.getStreamMinVolume(android.media.AudioManager.STREAM_VOICE_CALL)
            } else {
                0
            }
            val max = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL)
            val target = (audioManager.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL) + delta)
                .coerceIn(min, max)
            audioManager.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, target, 0)
            return
        }
        if (command == "AUDIO_MONITOR_REQUEST") {
            val privacy = getSharedPreferences("child_privacy", MODE_PRIVATE)
            if (!privacy.getBoolean("intercom_consent", false)) return
            ContextCompat.startForegroundService(
                this,
                android.content.Intent(this, AudioMonitorService::class.java).apply {
                    action = AudioMonitorService.ACTION_START
                    putExtra(AudioMonitorService.EXTRA_FAMILY_ID, message.data["familyId"])
                    putExtra(AudioMonitorService.EXTRA_SESSION_ID, message.data["sessionId"])
                }
            )
            return
        }
        if (command == "AUDIO_MONITOR_STOP") {
            // Must go through ACTION_STOP -> stopSession(), not a bare
            // stopService(). A raw stopService() forces an immediate
            // onDestroy(), which closes the WebRTC peer and disposes the
            // audio track/source synchronously with no delay. That is
            // exactly the race the staged teardown in stopSession() exists
            // to avoid (native AudioRecord/WebRTC crashes on some OEMs,
            // see CLEANUP_DELAY_MILLIS/SESSION_PEER_CLOSE_DELAY_MILLIS).
            // Going through onStartCommand's ACTION_STOP keeps that safe,
            // staged cleanup so the service remains healthy for the next
            // parent request.
            ContextCompat.startForegroundService(
                this,
                android.content.Intent(this, AudioMonitorService::class.java)
                    .setAction(AudioMonitorService.ACTION_STOP)
            )
            return
        }
        if (command != "CALL_PARENT") return
        CoroutineScope(Dispatchers.IO).launch {
            val phone = FirebaseRepository().parentPhone() ?: return@launch
            val intent = android.content.Intent(android.content.Intent.ACTION_CALL, android.net.Uri.parse("tel:${android.net.Uri.encode(phone)}"))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            if (ContextCompat.checkSelfPermission(
                    this@ChildMessagingService,
                    Manifest.permission.CALL_PHONE
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                runCatching { startActivity(intent) }
            }
        }
    }
}
