package dev.together.p2p.location

import dev.together.p2p.storage.SharedPlaceEntity

data class SharedPlaceEvaluation(
    val currentPlace: SharedPlaceEntity?,
    val newlyArrivedPlace: SharedPlaceEntity?,
)

/**
 * Evaluates which "Shared Place" (e.g. Home, Work, Favorite Cafe) the partner is currently inside,
 * using an outer exit hysteresis buffer so small GPS drift near the border does not spam notifications.
 */
object SharedPlaceMonitor {
    const val EXIT_HYSTERESIS_METERS = 35f

    fun evaluatePartnerPlace(
        lat: Double?,
        lng: Double?,
        isPaused: Boolean,
        places: List<SharedPlaceEntity>,
        previousPlaceId: String?,
    ): SharedPlaceEvaluation {
        if (isPaused || lat == null || lng == null) {
            return SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null)
        }
        val activePlaces = places.filter { !it.isDeleted }
        if (activePlaces.isEmpty()) {
            return SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null)
        }

        // First pick nearest active place strictly inside its configured radius
        val insideMatch = activePlaces
            .map { place -> place to GeoMath.distanceMeters(lat, lng, place.lat, place.lng) }
            .filter { (place, dist) -> dist <= place.radiusMeters }
            .minByOrNull { (_, dist) -> dist }
            ?.first

        if (insideMatch != null) {
            val arrived = if (insideMatch.placeId != previousPlaceId) insideMatch else null
            return SharedPlaceEvaluation(currentPlace = insideMatch, newlyArrivedPlace = arrived)
        }

        // Otherwise keep previousPlaceId if still within hysteresis margin
        if (previousPlaceId != null) {
            val prevPlace = activePlaces.firstOrNull { it.placeId == previousPlaceId }
            if (prevPlace != null) {
                val dist = GeoMath.distanceMeters(lat, lng, prevPlace.lat, prevPlace.lng)
                if (dist <= prevPlace.radiusMeters + EXIT_HYSTERESIS_METERS) {
                    return SharedPlaceEvaluation(currentPlace = prevPlace, newlyArrivedPlace = null)
                }
            }
        }

        return SharedPlaceEvaluation(currentPlace = null, newlyArrivedPlace = null)
    }
}
