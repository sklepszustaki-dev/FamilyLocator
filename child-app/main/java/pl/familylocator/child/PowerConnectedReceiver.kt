package pl.familylocator.child

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.UserManager
import androidx.core.content.ContextCompat

/**
 * Wznawia synchronizację i śledzenie po podłączeniu telefonu do zasilania.
 *
 * Android może odmówić uruchomienia usługi lokalizacyjnej z tła, szczególnie po
 * ręcznym użyciu „Wymuś zatrzymanie”. W takim przypadku WorkManager zachowuje
 * zaplanowaną synchronizację, a usługa ruszy przy następnym dozwolonym starcie.
 */
class PowerConnectedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_POWER_CONNECTED) return

        val pendingResult = goAsync()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val userManager = context.getSystemService(UserManager::class.java)
            if (userManager != null && !userManager.isUserUnlocked) {
                // The receiver is direct-boot aware, but the tracking store
                // and Firebase credentials live in credential-protected
                // storage. BOOT_COMPLETED will retry after the first unlock.
                pendingResult.finish()
                return
            }
        }
        val powerManager = context.getSystemService(PowerManager::class.java)
        val wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "${context.packageName}:power-connected"
        )

        try {
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MILLIS)
            LocationSyncWorker.enqueue(context)

            val locationGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (locationGranted) {
                val serviceIntent = Intent(context, LocationTrackingService::class.java)
                    .setAction(LocationTrackingService.ACTION_POWER_CONNECTED)

                runCatching {
                    ContextCompat.startForegroundService(context, serviceIntent)
                }.onFailure { error ->
                    val startBlocked =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            error is ForegroundServiceStartNotAllowedException

                    if (!startBlocked) {
                        LocationSyncWorker.enqueue(context)
                    }
                }
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
            pendingResult.finish()
        }
    }

    companion object {
        private const val WAKE_LOCK_TIMEOUT_MILLIS = 30_000L
    }
}
