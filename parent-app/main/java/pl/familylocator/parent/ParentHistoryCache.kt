package pl.familylocator.parent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import pl.familylocator.shared.LocationPoint
import com.google.firebase.Timestamp

internal object ParentHistoryCache {
    private const val PREFS = "parent_history_cache"
    private const val LAST_FAMILY = "last_family"
    private const val LAST_CHILD = "last_child"

    fun lastSession(context: Context): Pair<String, String?>? {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val familyId = preferences.getString(LAST_FAMILY, null)?.takeIf { it.isNotBlank() } ?: return null
        return familyId to preferences.getString(LAST_CHILD, null)?.takeIf { it.isNotBlank() }
    }

    fun rememberSession(context: Context, familyId: String, childUid: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(LAST_FAMILY, familyId)
            .putString(LAST_CHILD, childUid.orEmpty())
            .commit()
    }

    fun read(context: Context, familyId: String, childUid: String?): List<LocationPoint> = runCatching {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key(familyId, childUid), null) ?: return emptyList()
        val array = JSONArray(raw)
        buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.getJSONObject(index)
                add(
                    LocationPoint(
                        id = item.optString("id"),
                        latitude = item.getDouble("lat"),
                        longitude = item.getDouble("lon"),
                        accuracyMeters = item.optDouble("accuracy", 0.0),
                        speedMetersPerSecond = item.optDouble("speed", 0.0),
                        batteryPercent = item.optInt("battery", 0),
                        moving = item.optBoolean("moving", false),
                        tripId = item.optString("tripId"),
                        recordedAt = Timestamp(item.optLong("recordedAt", 0L) / 1000, 0)
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    fun write(context: Context, familyId: String, childUid: String?, points: List<LocationPoint>) {
        runCatching {
            val previous = read(context, familyId, childUid)
            val merged = (previous + points)
                .distinctBy { "${it.id}:${it.recordedAt.seconds}" }
                .sortedByDescending { it.recordedAt }
                .take(1000)
            val array = JSONArray()
            merged.forEach { point ->
                array.put(JSONObject().apply {
                    put("id", point.id)
                    put("lat", point.latitude)
                    put("lon", point.longitude)
                    put("accuracy", point.accuracyMeters)
                    put("speed", point.speedMetersPerSecond)
                    put("battery", point.batteryPercent)
                    put("moving", point.moving)
                    put("tripId", point.tripId)
                    put("recordedAt", point.recordedAt.toDate().time)
                })
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(key(familyId, childUid), array.toString())
                .putString(LAST_FAMILY, familyId)
                .putString(LAST_CHILD, childUid.orEmpty())
                .commit()
        }
    }

    private fun key(familyId: String, childUid: String?): String =
        "history:${familyId}:${childUid.orEmpty()}"
}
