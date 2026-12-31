package dev.together.p2p.location

import dev.together.p2p.storage.SharedPlaceEntity

data class SharedPlaceEvaluation(
    val currentPlace: SharedPlaceEntity?,
    val newlyArrivedPlace: SharedPlaceEntity?,
    val departedPlace: SharedPlaceEntity? = null,
)

/**
 * Evaluates which "Shared Place" (e.g. Home, Work, Favorite Cafe) the partner is currently inside,
 * using an outer exit hysteresis buffer so small GPS drift near the border does not spam notifications.
 */
/**
 * Stateful departure confirmation tracker for geofenced places. Prevents single
 * 50-200m coordinate bounces from firing false "покинул(а) дом" alerts while
 * keeping crisp GPS moves (>= 150m beyond hysteresis at <= 20m accuracy) instant.
 */
class PlaceDepartureGuard {
    private data class PendingExit(
        val placeId: String,
        val firstOutsideUtcMs: Long,
        val consecutiveOutsideCount: Int,
    )

    private var pendingExit: PendingExit? = null

    @Synchronized
    fun confirmEvaluation(
        eval: SharedPlaceEvaluation,
        lat: Double?,
        lng: Double?,
        accuracyMeters: Float?,
        previousPlaceId: String?,
        places: List<SharedPlaceEntity>,
        timestampUtcMs: Long = System.currentTimeMillis(),
    ): SharedPlaceEvaluation {
        val departed = eval.departedPlace
        if (departed == null) {
            pendingExit = null
            return eval
        }
        val prevPlace = places.firstOrNull { !it.isDeleted && it.placeId == previousPlaceId }
            ?: run {
                pendingExit = null
                return eval
            }
        if (lat == null || lng == null) {
            pendingExit = null
            return eval
        }

        val dist = GeoMath.distanceMeters(lat, lng, prevPlace.lat, prevPlace.lng)
        val highPrecisionFarExit = (accuracyMeters == null || (accuracyMeters.isFinite() && accuracyMeters <= 20f)) &&
            dist >= prevPlace.radiusMeters + SharedPlaceMonitor.EXIT_HYSTERESIS_METERS + 150f
        if (highPrecisionFarExit) {
            pendingExit = null
            return eval
        }

        val prevPending = pendingExit
        val nextPending = if (prevPending != null && prevPending.placeId == prevPlace.placeId) {
            prevPending.copy(consecutiveOutsideCount = prevPending.consecutiveOutsideCount + 1)
        } else {
            PendingExit(
                placeId = prevPlace.placeId,
                firstOutsideUtcMs = timestampUtcMs,
                consecutiveOutsideCount = 1,
            )
        }
        pendingExit = nextPending

        val elapsedMs = (timestampUtcMs - nextPending.firstOutsideUtcMs).coerceAtLeast(0L)
        val confirmed = (nextPending.consecutiveOutsideCount >= 2 && elapsedMs >= 15_000L) ||
            nextPending.consecutiveOutsideCount >= 3
        if (confirmed) {
            pendingExit = null
            return eval
        }

        // Hold inside previous place until sustained departure is confirmed
        return SharedPlaceEvaluation(
            currentPlace = prevPlace,
            newlyArrivedPlace = null,
            departedPlace = null,
        )
    }

    @Synchronized
    fun reset() {
        pendingExit = null
    }
}

object SharedPlaceMonitor {
    const val EXIT_HYSTERESIS_METERS = 35f

    fun evaluateSelfPlace(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
        accuracyMeters: Float? = null,
    ): SharedPlaceEvaluation = evaluateWithAccuracy(lat, lng, isPaused, places, previousPlaceId, accuracyMeters)

    fun evaluatePartnerPlace(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
        accuracyMeters: Float? = null,
    ): SharedPlaceEvaluation = evaluateWithAccuracy(lat, lng, isPaused, places, previousPlaceId, accuracyMeters)

    private fun evaluateWithAccuracy(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
        accuracyMeters: Float?,
    ): SharedPlaceEvaluation {
        val base = evaluatePlace(lat, lng, isPaused, places, previousPlaceId)
        if (isPaused || lat == null || lng == null || accuracyMeters == null || !accuracyMeters.isFinite()) {
            return base
        }

        // Do not announce entry on ultra-coarse fixes that falsely overlap a place across the neighborhood
        if (base.newlyArrivedPlace != null && previousPlaceId == null &&
            accuracyMeters > maxOf(80f, base.newlyArrivedPlace.radiusMeters * 0.9f)
        ) {
            return SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null, departedPlace = null)
        }

        // Do not report exit while accuracy uncertainty circle still touches (radius + hysteresis)
        if (base.departedPlace != null && accuracyMeters > 15f) {
            val prevPlace = places.firstOrNull { !it.isDeleted && it.placeId == previousPlaceId }
            if (prevPlace != null) {
                val dist = GeoMath.distanceMeters(lat, lng, prevPlace.lat, prevPlace.lng)
                val accuracySlack = minOf(accuracyMeters * 0.85f, 120f)
                if (dist - accuracySlack <= prevPlace.radiusMeters + EXIT_HYSTERESIS_METERS) {
                    return SharedPlaceEvaluation(currentPlace = prevPlace, newlyArrivedPlace = null, departedPlace = null)
                }
            }
        }
        return base
    }

    private fun evaluatePlace(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
    ): SharedPlaceEvaluation {
        if (isPaused || lat == null || lng == null) {
            return SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null, departedPlace = null)
        }
        val activePlaces = places.filter { !it.isDeleted }
        if (activePlaces.isEmpty()) {
            return SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null, departedPlace = null)
        }

        val withDist = activePlaces.map { place -> place to GeoMath.distanceMeters(lat, lng, place.lat, place.lng) }
        val prevEntry = previousPlaceId?.let { prevId -> withDist.firstOrNull { (place, _) -> place.placeId == prevId } }

        // Keep previous place while still inside its hysteresis band unless entering a strictly smaller nested place
        // or moving firmly (<70% radius) into another place. Prevents overlapping-circle flip-flop jitter.
        if (prevEntry != null && prevEntry.second <= prevEntry.first.radiusMeters + EXIT_HYSTERESIS_METERS) {
            val prevPlace = prevEntry.first
            val insideMatch = withDist
                .filter { (place, dist) ->
                    dist <= place.radiusMeters && place.placeId != prevPlace.placeId && (
                        (place.radiusMeters < prevPlace.radiusMeters && prevEntry.second <= prevPlace.radiusMeters) ||
                            dist <= place.radiusMeters * 0.7f
                        )
                }
                .minByOrNull { (_, dist) -> dist }
                ?.first
            if (insideMatch != null) {
                return SharedPlaceEvaluation(
                    currentPlace = insideMatch,
                    newlyArrivedPlace = insideMatch,
                    departedPlace = prevPlace,
                )
            }
            return SharedPlaceEvaluation(currentPlace = prevPlace, newlyArrivedPlace = null, departedPlace = null)
        }

        val insideMatch = withDist
            .filter { (place, dist) -> dist <= place.radiusMeters }
            .minByOrNull { (_, dist) -> dist }
            ?.first

        return if (insideMatch != null) {
            val arrived = if (insideMatch.placeId != previousPlaceId) insideMatch else null
            val departed = if (previousPlaceId != null && insideMatch.placeId != previousPlaceId) prevEntry?.first else null
            SharedPlaceEvaluation(currentPlace = insideMatch, newlyArrivedPlace = arrived, departedPlace = departed)
        } else {
            SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null, departedPlace = prevEntry?.first)
        }
    }
}
