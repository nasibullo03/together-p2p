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
object SharedPlaceMonitor {
    const val EXIT_HYSTERESIS_METERS = 35f

    fun evaluateSelfPlace(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
    ): SharedPlaceEvaluation = evaluatePlace(lat, lng, isPaused, places, previousPlaceId)

    fun evaluatePartnerPlace(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
    ): SharedPlaceEvaluation = evaluatePlace(lat, lng, isPaused, places, previousPlaceId)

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
