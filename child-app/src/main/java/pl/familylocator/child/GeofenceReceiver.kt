package pl.familylocator.child

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import pl.familylocator.shared.FirebaseRepository

class GeofenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) return
        val inside = event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_ENTER
        val ids = event.triggeringGeofences?.map { it.requestId }.orEmpty()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repository = FirebaseRepository()
                val familyId = repository.currentFamilyId() ?: return@launch
                ids.forEach { repository.updateFlagState(familyId, it, inside) }
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Strefy", NotificationManager.IMPORTANCE_DEFAULT))
                manager.notify(
                    (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
                    NotificationCompat.Builder(context, CHANNEL)
                        .setSmallIcon(android.R.drawable.ic_dialog_map)
                        .setContentTitle("Zmiana strefy")
                        .setContentText(if (inside) "Telefon dziecka wjechał do zapisanej strefy." else "Telefon dziecka opuścił zapisaną strefę.")
                        .setAutoCancel(true).build()
                )
            } finally {
                pending.finish()
            }
        }
    }

    companion object { private const val CHANNEL = "geofence_events" }
}
