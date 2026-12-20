package pl.familylocator.child

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat

/**
 * Explicit, user-enabled keep-alive for the consented intercom service.
 * This service deliberately does not read window content or perform gestures.
 */
class IntercomAccessibilityService : AccessibilityService() {
    private var lastArmRequestAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        markServiceState(true)
        requestIntercomArm()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // The event is only a lifecycle opportunity. No screen content is read.
        requestIntercomArm()
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        markServiceState(false)
        super.onDestroy()
    }

    private fun requestIntercomArm() {
        val now = System.currentTimeMillis()
        if (now - lastArmRequestAt < REARM_THROTTLE_MILLIS) return
        val preferences = getSharedPreferences(PRIVACY_PREFS, MODE_PRIVATE)
        if (!preferences.getBoolean(INTERCOM_CONSENT_KEY, false)) return
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        lastArmRequestAt = now
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, AudioMonitorService::class.java)
                    .setAction(AudioMonitorService.ACTION_ARM)
            )
        }
    }

    private fun markServiceState(enabled: Boolean) {
        getSharedPreferences(PRIVACY_PREFS, MODE_PRIVATE)
            .edit()
            .putBoolean(ACCESSIBILITY_SERVICE_ENABLED_KEY, enabled)
            .commit()
    }

    companion object {
        const val PRIVACY_PREFS = "child_privacy"
        const val INTERCOM_CONSENT_KEY = "intercom_consent"
        const val ACCESSIBILITY_SERVICE_ENABLED_KEY = "accessibility_service_enabled"
        private const val REARM_THROTTLE_MILLIS = 30_000L
    }
}
