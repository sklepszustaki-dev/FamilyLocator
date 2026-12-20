package pl.familylocator.parent

import com.google.firebase.Timestamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.familylocator.shared.LocationPoint

class LocationHistorySemanticsTest {
    @Test
    fun gpsJitterDoesNotCreateRoute() {
        val points = listOf(
            point(0, 52.00000, 23.00000, moving = false),
            point(3, 52.00008, 23.00000, moving = false),
            point(6, 51.99994, 23.00002, moving = false),
            point(9, 52.00004, 22.99996, moving = false),
            point(12, 51.99998, 23.00003, moving = false)
        )

        assertTrue(LocationHistorySemantics.segmentRoutes(points).isEmpty())
    }

    @Test
    fun twoRealMovementStepsCreateOneRoute() {
        val points = listOf(
            point(0, 52.00000, 23.00000, moving = false),
            point(3, 52.00035, 23.00000, moving = true),
            point(6, 52.00070, 23.00000, moving = true),
            point(9, 52.00105, 23.00000, moving = true)
        )

        val routes = LocationHistorySemantics.segmentRoutes(points)

        assertEquals(1, routes.size)
        assertTrue(routes.single().size >= 3)
    }

    @Test
    fun tenMinuteQuietWindowStartsANewRoute() {
        val points = listOf(
            point(0, 52.00000, 23.00000, moving = false),
            point(3, 52.00035, 23.00000, moving = true),
            point(6, 52.00070, 23.00000, moving = true),
            point(606, 52.00105, 23.00000, moving = false),
            point(609, 52.00140, 23.00000, moving = true),
            point(612, 52.00175, 23.00000, moving = true)
        )

        assertEquals(2, LocationHistorySemantics.segmentRoutes(points).size)
    }

    private fun point(
        seconds: Long,
        latitude: Double,
        longitude: Double,
        moving: Boolean
    ) = LocationPoint(
        id = seconds.toString(),
        latitude = latitude,
        longitude = longitude,
        accuracyMeters = 5.0,
        speedMetersPerSecond = if (moving) 2.0 else 0.0,
        moving = moving,
        recordedAt = Timestamp(seconds, 0)
    )
}
