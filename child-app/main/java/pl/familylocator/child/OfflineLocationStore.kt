package pl.familylocator.child

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class PendingLocation(
    val id: Long,
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Double,
    val speedMetersPerSecond: Double,
    val batteryPercent: Int,
    val moving: Boolean,
    val tripId: String,
    val recordedAtMillis: Long
)

class OfflineLocationStore(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onCreate(database: SQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE pending_locations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                accuracy_meters REAL NOT NULL,
                speed_meters_per_second REAL NOT NULL,
                battery_percent INTEGER NOT NULL,
                moving INTEGER NOT NULL,
                trip_id TEXT NOT NULL DEFAULT '',
                recorded_at_millis INTEGER NOT NULL
            )
            """.trimIndent()
        )
        database.execSQL(
            "CREATE INDEX idx_pending_locations_time ON pending_locations(recorded_at_millis)"
        )
    }

    override fun onUpgrade(database: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) database.execSQL("ALTER TABLE pending_locations ADD COLUMN trip_id TEXT NOT NULL DEFAULT ''")
    }

    fun insert(location: PendingLocation): Long {
        val values = ContentValues().apply {
            put("latitude", location.latitude)
            put("longitude", location.longitude)
            put("accuracy_meters", location.accuracyMeters)
            put("speed_meters_per_second", location.speedMetersPerSecond)
            put("battery_percent", location.batteryPercent)
            put("moving", if (location.moving) 1 else 0)
            put("trip_id", location.tripId)
            put("recorded_at_millis", location.recordedAtMillis)
        }
        return writableDatabase.insertOrThrow("pending_locations", null, values)
    }

    fun oldest(limit: Int = 200): List<PendingLocation> {
        val result = mutableListOf<PendingLocation>()
        readableDatabase.query(
            "pending_locations",
            null,
            null,
            null,
            null,
            null,
            "recorded_at_millis ASC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += PendingLocation(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    latitude = cursor.getDouble(cursor.getColumnIndexOrThrow("latitude")),
                    longitude = cursor.getDouble(cursor.getColumnIndexOrThrow("longitude")),
                    accuracyMeters = cursor.getDouble(
                        cursor.getColumnIndexOrThrow("accuracy_meters")
                    ),
                    speedMetersPerSecond = cursor.getDouble(
                        cursor.getColumnIndexOrThrow("speed_meters_per_second")
                    ),
                    batteryPercent = cursor.getInt(
                        cursor.getColumnIndexOrThrow("battery_percent")
                    ),
                    moving = cursor.getInt(cursor.getColumnIndexOrThrow("moving")) == 1,
                    tripId = cursor.getString(cursor.getColumnIndexOrThrow("trip_id")),
                    recordedAtMillis = cursor.getLong(
                        cursor.getColumnIndexOrThrow("recorded_at_millis")
                    )
                )
            }
        }
        return result
    }

    fun delete(id: Long) {
        writableDatabase.delete("pending_locations", "id = ?", arrayOf(id.toString()))
    }

    fun count(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM pending_locations", null).use {
            it.moveToFirst()
            it.getInt(0)
        }

    companion object {
        private const val DATABASE_NAME = "offline_locations.db"
        private const val DATABASE_VERSION = 2
    }
}
