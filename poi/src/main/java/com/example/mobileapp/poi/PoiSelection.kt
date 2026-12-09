package com.example.mobileapp.poi

import java.io.IOException

/** Thrown when the AI model can't be reached or gives an unusable answer. */
class PoiSelectionException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * The POIs an AI model picked from the search candidates.
 *
 * @property pois the picked POIs, best first. May be fewer than [requestedCount] when the model
 *   returned fewer valid picks.
 * @property reasons the model's short justification, by [Poi.id].
 * @property minDistanceKm the spacing the model was asked to keep between picks.
 * @property elapsedMs how long the model took to answer.
 * @property closePairCount how many pairs of picks are closer than [minDistanceKm]; the spacing is
 *   only a soft rule for the model, so this shows how well it was followed.
 */
data class PoiSelection(
    val pois: List<Poi>,
    val reasons: Map<String, String>,
    val requestedCount: Int,
    val minDistanceKm: Double,
    val model: String,
    val elapsedMs: Long,
) {
    val closePairCount: Int = countClosePairs(pois, minDistanceKm)

    /** 1-based rank of the POI among the picks, or `null` when it wasn't picked. */
    fun rankOf(poi: Poi): Int? = pois.indexOfFirst { it.id == poi.id }.takeIf { it >= 0 }?.plus(1)

    companion object {
        fun countClosePairs(pois: List<Poi>, minDistanceKm: Double): Int {
            var count = 0
            for (i in pois.indices) for (j in i + 1 until pois.size) {
                if (pois[i].distanceKmTo(pois[j].latitude, pois[j].longitude) < minDistanceKm) count++
            }
            return count
        }
    }
}

/** Picks the best POIs out of the search candidates; [GeminiPoiSelector] in production. */
interface PoiSelector {
    /**
     * Chooses [count] of [candidates] (which must hold more than [count] POIs), trying to keep
     * them at least [minDistanceKm] apart. [originLatitude]/[originLongitude] is the trip's start.
     *
     * @throws PoiSelectionException when the model fails or its answer can't be used.
     */
    suspend fun select(
        candidates: List<Poi>,
        count: Int,
        minDistanceKm: Double,
        originLatitude: Double,
        originLongitude: Double,
    ): PoiSelection
}
