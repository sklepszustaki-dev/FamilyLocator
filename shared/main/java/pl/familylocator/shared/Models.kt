package pl.familylocator.shared

import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.GeoPoint

data class LocationPoint(
    val id: String = "",
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val accuracyMeters: Double = 0.0,
    val speedMetersPerSecond: Double = 0.0,
    val batteryPercent: Int = 0,
    val moving: Boolean = false,
    val tripId: String = "",
    val recordedAt: Timestamp = Timestamp.now()
) {
    companion object {
        fun from(document: DocumentSnapshot): LocationPoint? {
            val point = document.getGeoPoint("position") ?: return null
            return LocationPoint(
                id = document.id,
                latitude = point.latitude,
                longitude = point.longitude,
                accuracyMeters = document.getDouble("accuracyMeters") ?: 0.0,
                speedMetersPerSecond = document.getDouble("speedMetersPerSecond") ?: 0.0,
                batteryPercent = document.getLong("batteryPercent")?.toInt() ?: 0,
                moving = document.getBoolean("moving") ?: false,
                tripId = document.getString("tripId").orEmpty(),
                recordedAt = document.getTimestamp("recordedAt") ?: Timestamp.now()
            )
        }

        fun map(
            latitude: Double,
            longitude: Double,
            accuracy: Double,
            speed: Double,
            battery: Int,
            moving: Boolean,
            tripId: String = "",
            recordedAt: Timestamp = Timestamp.now()
        ): Map<String, Any> = mapOf(
            "position" to GeoPoint(latitude, longitude),
            "accuracyMeters" to accuracy,
            "speedMetersPerSecond" to speed,
            "batteryPercent" to battery,
            "moving" to moving,
            "tripId" to tripId,
            "recordedAt" to recordedAt
        )
    }
}

data class ChildAccount(
    val uid: String = "",
    val name: String = ""
) {
    companion object {
        fun from(document: DocumentSnapshot): ChildAccount =
            ChildAccount(
                uid = document.getString("childUid").orEmpty().ifBlank { document.id },
                name = document.getString("childName").orEmpty().ifBlank { "Dziecko" }
            )
    }
}

data class PlaceFlag(
    val id: String = "",
    val name: String = "",
    val latitude: Double = 0.0,
    val longitude: Double = 0.0,
    val radiusMeters: Double = 150.0,
    val childInside: Boolean = false,
    val updatedAt: Timestamp = Timestamp.now()
) {
    companion object {
        fun from(document: DocumentSnapshot): PlaceFlag? {
            val point = document.getGeoPoint("position") ?: return null
            return PlaceFlag(
                id = document.id,
                name = document.getString("name").orEmpty(),
                latitude = point.latitude,
                longitude = point.longitude,
                radiusMeters = document.getDouble("radiusMeters") ?: 150.0,
                childInside = document.getBoolean("childInside") ?: false,
                updatedAt = document.getTimestamp("updatedAt") ?: Timestamp.now()
            )
        }
    }
}

data class SafetyEvent(
    val id: String = "",
    val type: String = "",
    val childName: String = "Dziecko",
    val latitude: Double? = null,
    val longitude: Double? = null,
    val createdAt: Timestamp = Timestamp.now()
) {
    companion object {
        fun from(document: DocumentSnapshot): SafetyEvent = SafetyEvent(
            id = document.id,
            type = document.getString("type").orEmpty(),
            childName = document.getString("childName").orEmpty().ifBlank { "Dziecko" },
            latitude = document.getDouble("latitude"),
            longitude = document.getDouble("longitude"),
            createdAt = document.getTimestamp("createdAt") ?: Timestamp.now()
        )
    }
}
