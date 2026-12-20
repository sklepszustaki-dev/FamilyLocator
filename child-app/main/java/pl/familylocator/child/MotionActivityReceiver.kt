package pl.familylocator.child

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/**
 * Receives Play Services activity transitions while the screen is off. It
 * never records audio and only switches the already-running location service
 * between the idle and high-frequency profiles.
 */
class MotionActivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        // Exit events arrive in a separate callback on some Play Services
        // versions. They are not evidence of a new stop, so only an ENTER
        // transition changes the location profile. This prevents a walking /
        // vehicle transition from repeatedly toggling high-frequency mode.
        val enterEvents = result.transitionEvents.filter {
            it.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER
        }
        val enterEvent = enterEvents.firstOrNull { it.activityType != DetectedActivity.STILL }
            ?: enterEvents.firstOrNull()
            ?: return
        val moving = enterEvent.activityType != DetectedActivity.STILL
        val action = if (moving) {
            LocationTrackingService.ACTION_MOTION_STARTED
        } else {
            LocationTrackingService.ACTION_MOTION_STOPPED
        }
        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "${context.packageName}:motion-transition"
        )
        runCatching { wakeLock.acquire(20_000L) }
        try {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, LocationTrackingService::class.java).setAction(action)
                )
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }
}
