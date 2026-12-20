package pl.familylocator.parent

import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

class ParentMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        // Token jest również odświeżany przy następnym uruchomieniu aplikacji.
    }

    override fun onMessageReceived(message: RemoteMessage) {
        if (message.data["command"] == "MOVEMENT_DETECTED") {
            val preferences = getSharedPreferences("parent_settings", MODE_PRIVATE)
            if (!preferences.getBoolean("movement_notifications", true)) return
            val now = System.currentTimeMillis()
            val eventId = message.data["eventId"].orEmpty()
            val lastEventId = preferences.getString("last_movement_event_id", null)
            val lastNotificationAt = preferences.getLong("last_movement_notification_at", 0L)
            if ((eventId.isNotBlank() && eventId == lastEventId) ||
                now - lastNotificationAt < MOVEMENT_NOTIFICATION_COOLDOWN_MILLIS
            ) return
            preferences.edit()
                .putString("last_movement_event_id", eventId)
                .putLong("last_movement_notification_at", now)
                .commit()
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(MOVEMENT_CHANNEL, "Ruch dziecka", NotificationManager.IMPORTANCE_DEFAULT))
            manager.notify(MOVEMENT_NOTIFICATION_ID, NotificationCompat.Builder(this, MOVEMENT_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("Wykryto ruch")
                .setContentText("Telefon dziecka rozpoczął przemieszczanie się.")
                .setAutoCancel(true).build())
            return
        }
        if (message.data["command"] == "SAFETY_EVENT") {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(SAFETY_CHANNEL, "Bezpieczeństwo", NotificationManager.IMPORTANCE_DEFAULT)
            )
            manager.notify(
                (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
                NotificationCompat.Builder(this, SAFETY_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                    .setContentTitle("Meldunek od dziecka")
                    .setContentText("Dziecko potwierdziło, że jest bezpieczne.")
                    .setAutoCancel(true)
                    .build()
            )
            return
        }
        if (message.data["command"] == "LOW_BATTERY") {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(SAFETY_CHANNEL, "Bezpieczeństwo", NotificationManager.IMPORTANCE_DEFAULT)
            )
            manager.notify(
                (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
                NotificationCompat.Builder(this, SAFETY_CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("Niski poziom baterii")
                    .setContentText("Telefon dziecka ma ${message.data["battery"] ?: "niską"}% baterii.")
                    .setAutoCancel(true)
                    .build()
            )
            return
        }
        if (message.data["command"] != "GEOFENCE_CHANGED") return
        val inside = message.data["inside"] == "true"
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Strefy dziecka", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(
            (System.currentTimeMillis() % Int.MAX_VALUE).toInt(),
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle(message.data["name"] ?: "Strefa")
                .setContentText(if (inside) "Dziecko weszło do strefy." else "Dziecko opuściło strefę.")
                .setAutoCancel(true).build()
        )
    }

    companion object {
        private const val CHANNEL = "geofence_parent_events"
        private const val MOVEMENT_CHANNEL = "movement_parent_events"
        private const val SAFETY_CHANNEL = "safety_parent_events"
        private const val MOVEMENT_NOTIFICATION_ID = 4101
        private const val MOVEMENT_NOTIFICATION_COOLDOWN_MILLIS = 10 * 60 * 1000L
    }
}
