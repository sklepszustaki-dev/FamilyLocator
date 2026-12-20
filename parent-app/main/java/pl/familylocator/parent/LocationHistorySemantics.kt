package pl.familylocator.parent

import pl.familylocator.shared.LocationPoint

/**
 * Pure history rules used by the parent UI.  The child already marks points
 * as moving using activity sensors; the parent additionally requires a real
 * displacement so GPS drift does not become a new route.
 */
internal object LocationHistorySemantics {
    const val ROUTE_BREAK_MILLIS = 10 * 60 * 1000L

    private const val MIN_REAL_MOVEMENT_METERS = 25.0
    private const val MAX_ACCURACY_THRESHOLD_METERS = 150.0
    private const val MOVEMENT_SPEED_THRESHOLD_METERS_PER_SECOND = 0.8
    private const val MIN_MOVEMENT_STEPS = 2
    private const val MIN_ROUTE_DISTANCE_METERS = 40.0
    private const val ROUTE_POINT_DISTANCE_METERS = 25.0

    fun segmentRoutes(points: List<LocationPoint>): List<List<LocationPoint>> {
        val sorted = points
            .filter(::isValidPoint)
            .sortedBy { it.recordedAt }
        if (sorted.size < 2) return emptyList()

        val routes = mutableListOf<List<LocationPoint>>()
        var current = mutableListOf<LocationPoint>()
        var lastMeaningful: LocationPoint? = null
        var meaningfulSteps = 0
        var previous = sorted.first()

        fun finishCurrentRoute() {
            if (current.isNotEmpty() && meaningfulSteps >= MIN_MOVEMENT_STEPS) {
                val compact = compactRoute(current)
                if (compact.size >= 2 && routeDistanceMeters(compact) >= MIN_ROUTE_DISTANCE_METERS) {
                    routes += compact
                }
            }
            current = mutableListOf()
            lastMeaningful = null
            meaningfulSteps = 0
        }

        sorted.drop(1).forEach { point ->
            val gapMillis = elapsedMillis(previous, point)
            if (gapMillis > ROUTE_BREAK_MILLIS) {
                finishCurrentRoute()
            }

            // A full ten-minute quiet window ends a route even when the child
            // keeps sending heartbeat points with the same trip id.
            if (current.isNotEmpty() && lastMeaningful != null &&
                elapsedMillis(lastMeaningful!!, point) >= ROUTE_BREAK_MILLIS
            ) {
                finishCurrentRoute()
            }

            val reference = lastMeaningful ?: current.lastOrNull() ?: previous
            val displacement = distanceMeters(reference, point)
            val movementEvidence = point.moving ||
                point.speedMetersPerSecond >= MOVEMENT_SPEED_THRESHOLD_METERS_PER_SECOND
            val threshold = movementThreshold(reference, point)

            if (movementEvidence && displacement >= threshold) {
                if (current.isEmpty()) current += previous
                current += point
                lastMeaningful = point
                meaningfulSteps += 1
            }
            previous = point
        }
        finishCurrentRoute()
        return routes.sortedByDescending { it.firstOrNull()?.recordedAt }
    }

    /** Returns the current trip line without stationary/GPS-jitter points. */
    fun activeRoute(points: List<LocationPoint>, tripId: String): List<LocationPoint> {
        val sorted = points
            .filter { it.tripId == tripId && isValidPoint(it) }
            .sortedBy { it.recordedAt }
        if (sorted.isEmpty()) return emptyList()
        val moving = sorted.filter {
            it.moving || it.speedMetersPerSecond >= MOVEMENT_SPEED_THRESHOLD_METERS_PER_SECOND
        }
        if (moving.isEmpty()) return emptyList()
        val start = sorted.lastOrNull { it.recordedAt <= moving.first().recordedAt } ?: moving.first()
        return compactRoute((listOf(start) + moving).distinctBy { "${it.id}:${it.recordedAt.seconds}" })
    }

    fun compactRoute(route: List<LocationPoint>): List<LocationPoint> {
        val valid = route.filter(::isValidPoint)
        if (valid.size <= 2) return valid.distinctBy { "${it.id}:${it.recordedAt.seconds}" }
        val compact = mutableListOf(valid.first())
        valid.drop(1).dropLast(1).forEach { point ->
            if (distanceMeters(compact.last(), point) >= ROUTE_POINT_DISTANCE_METERS) {
                compact += point
            }
        }
        compact += valid.last()
        return compact.distinctBy { "${it.id}:${it.recordedAt.seconds}" }
    }

    fun routeDistanceMeters(points: List<LocationPoint>): Double =
        points.zipWithNext().sumOf { (from, to) -> distanceMeters(from, to) }

    private fun isValidPoint(point: LocationPoint): Boolean =
        point.latitude in -90.0..90.0 && point.longitude in -180.0..180.0 &&
            (point.latitude != 0.0 || point.longitude != 0.0)

    private fun elapsedMillis(from: LocationPoint, to: LocationPoint): Long =
        (to.recordedAt.toDate().time - from.recordedAt.toDate().time).coerceAtLeast(0L)

    private fun movementThreshold(from: LocationPoint, to: LocationPoint): Double =
        maxOf(
            MIN_REAL_MOVEMENT_METERS,
            (from.accuracyMeters + to.accuracyMeters)
                .coerceIn(0.0, MAX_ACCURACY_THRESHOLD_METERS)
        )

    private fun distanceMeters(from: LocationPoint, to: LocationPoint): Double {
        val earthRadiusMeters = 6_371_000.0
        val lat1 = Math.toRadians(from.latitude)
        val lat2 = Math.toRadians(to.latitude)
        val dLat = Math.toRadians(to.latitude - from.latitude)
        val dLon = Math.toRadians(to.longitude - from.longitude)
        val a = kotlin.math.sin(dLat / 2) * kotlin.math.sin(dLat / 2) +
            kotlin.math.cos(lat1) * kotlin.math.cos(lat2) *
                kotlin.math.sin(dLon / 2) * kotlin.math.sin(dLon / 2)
        return earthRadiusMeters * 2 * kotlin.math.atan2(kotlin.math.sqrt(a), kotlin.math.sqrt(1 - a))
    }
}
