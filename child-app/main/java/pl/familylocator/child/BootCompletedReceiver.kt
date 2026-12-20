package pl.familylocator.child

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import androidx.core.content.ContextCompat

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_LOCKED_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED
            ) && action != Intent.ACTION_POWER_CONNECTED
        ) return

        // The location service is deliberately isolated in :geo, like the
        // original tracker. It is safe to request it again after boot/update;
        // START_STICKY and the service's interval guard make this idempotent.
        LocationSyncWorker.enqueue(context)
        val locationGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (locationGranted) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, LocationTrackingService::class.java)
                        .setAction(
                            when (action) {
                                Intent.ACTION_POWER_CONNECTED -> LocationTrackingService.ACTION_POWER_CONNECTED
                                else -> LocationTrackingService.ACTION_BOOT_COMPLETED
                            }
                        )
                )
            }
        }

        // Credential-protected preferences are unavailable during locked boot.
        // Do not touch the microphone consent until Android reports the user
        // storage as unlocked; the normal BOOT_COMPLETED broadcast will retry.
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) return

        val privacy = context.getSharedPreferences("child_privacy", Context.MODE_PRIVATE)
        val microphoneGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        // The service only arms its Firestore listener here; it does not open
        // AudioRecord until the child has already granted consent and the
        // parent starts a visible intercom session. Newer Android versions may
        // reject microphone FGS startup from BOOT_COMPLETED; in that case the
        // user must open the child app once after reboot.
        if (privacy.getBoolean("intercom_consent", false) && microphoneGranted) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, AudioMonitorService::class.java)
                        .setAction(AudioMonitorService.ACTION_ARM)
                )
            }
        }
    }
}
