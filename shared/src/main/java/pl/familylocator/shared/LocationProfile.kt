package pl.familylocator.shared

/**
 * Parent-controlled trade-off between battery/data usage and location
 * freshness/accuracy while the child is moving. Stored on the family
 * document (field [FIELD]) so a parent-side change is picked up by the
 * child app via a normal Firestore listener, without a new app version.
 */
enum class LocationProfile(val level: Int, val label: String) {
    BATTERY_SAVER(0, "Oszczędzanie baterii"),
    BALANCED(1, "Zbalansowany"),
    HIGH_ACCURACY(2, "Maksymalna dokładność");

    companion object {
        /** Field name on the `families/{familyId}` document. */
        const val FIELD = "locationProfile"
        const val DEFAULT_LEVEL = 1

        fun fromLevel(level: Int): LocationProfile =
            entries.firstOrNull { it.level == level } ?: BALANCED

        fun fromFirestoreValue(value: String?): LocationProfile =
            entries.firstOrNull { it.name == value } ?: BALANCED
    }
}

/** Concrete tracking parameters a [LocationProfile] maps to on the child device. */
data class LocationProfileSettings(
    val movingIntervalMillis: Long,
    val minMovingIntervalMillis: Long,
    val movingMinDistanceMeters: Float,
    val highAccuracyWhileMoving: Boolean
)

fun LocationProfile.settings(): LocationProfileSettings = when (this) {
    LocationProfile.BATTERY_SAVER -> LocationProfileSettings(
        movingIntervalMillis = 90_000L,
        minMovingIntervalMillis = 60_000L,
        movingMinDistanceMeters = 80f,
        highAccuracyWhileMoving = false
    )
    LocationProfile.BALANCED -> LocationProfileSettings(
        movingIntervalMillis = 30_000L,
        minMovingIntervalMillis = 20_000L,
        movingMinDistanceMeters = 30f,
        highAccuracyWhileMoving = true
    )
    LocationProfile.HIGH_ACCURACY -> LocationProfileSettings(
        movingIntervalMillis = 10_000L,
        minMovingIntervalMillis = 5_000L,
        movingMinDistanceMeters = 10f,
        highAccuracyWhileMoving = true
    )
}
