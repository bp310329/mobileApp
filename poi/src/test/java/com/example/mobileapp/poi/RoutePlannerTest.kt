package com.example.mobileapp.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class RoutePlannerTest {

    private val startLat = 50.0
    private val startLon = 20.0

    /** POI at [distanceKm] from the start in direction [bearingDeg] (flat-earth approximation). */
    private fun poi(id: Int, distanceKm: Double, bearingDeg: Double): Poi {
        val rad = Math.toRadians(bearingDeg)
        val lat = startLat + distanceKm * cos(rad) / 111.32
        val lon = startLon + distanceKm * sin(rad) / (111.32 * cos(Math.toRadians(startLat)))
        return Poi("node/$id", "POI $id", "tourism=attraction", null, lat, lon, PoiClass.A, emptyMap())
    }

    private fun randomCandidates(count: Int, random: Random) = List(count) { i ->
        poi(i, 3.0 + random.nextDouble() * 25.0, random.nextDouble() * 360.0)
    }

    @Test
    fun exactTourIsNeverLongerThanHeuristicTour() {
        val random = Random(1)
        repeat(50) {
            val points = randomCandidates(9, random)
            val all = listOf(startLat to startLon) + points.map { it.latitude to it.longitude }
            val dist = Array(all.size) { i ->
                DoubleArray(all.size) { j -> haversineKm(all[i].first, all[i].second, all[j].first, all[j].second) }
            }
            val stops = IntArray(points.size) { it + 1 }
            val heuristic = RoutePlanner.tourLength(RoutePlanner.heuristicTour(stops, dist), dist)
            val exact = RoutePlanner.tourLength(RoutePlanner.exactTour(stops, dist), dist)
            assertTrue("exact $exact > heuristic $heuristic", exact <= heuristic + 1e-9)
            assertEquals(stops.toSet(), RoutePlanner.exactTour(stops, dist).toSet())
        }
    }

    @Test
    fun planHitsTargetLengthWithRequestedStopCount() {
        val random = Random(7)
        for (stopCount in listOf(1, 3, 5, 10)) {
            repeat(30) {
                val candidates = randomCandidates(stopCount * 4, random)
                val route = RoutePlanner(Random(42)).plan(startLat, startLon, candidates, stopCount, targetRoadKm = 60.0)
                assertEquals(stopCount, route.stops.size)
                assertEquals(stopCount, route.stops.map { it.id }.toSet().size)
                assertEquals(route.straightLengthKm * RoutePlanner.ROAD_FACTOR, route.estimatedRoadKm, 1e-9)
                if (stopCount > 5) return@repeat // too many subsets to brute-force

                // Best achievable deviation over every subset; random data may not allow ±10 %.
                val bestDeviation = subsets(candidates.size, stopCount).minOf { subset ->
                    val loop = RoutePlanner().plan(startLat, startLon, subset.map { candidates[it] }, stopCount, 60.0)
                    abs(loop.lengthDeviation)
                }
                // Beyond ±10 % the score may still trade up to RANK_WEIGHT / (1 + OUT_OF_TOLERANCE_WEIGHT)
                // = 0.2 / 6 ≈ 3.4 points of length for better-ranked stops.
                val allowed = maxOf(0.10, bestDeviation + 0.035)
                assertTrue(
                    "stops=$stopCount: ${route.estimatedRoadKm} km vs 60 km (best possible ±${bestDeviation})",
                    abs(route.lengthDeviation) <= allowed,
                )
            }
        }
    }

    @Test
    fun prefersBetterRankedCandidatesWhenLengthAllows() {
        // Candidates 0..4 and 5..9 form two almost identical rings. With the target set to the
        // loop through the better-ranked ring, that ring is the best answer.
        val best = List(5) { poi(it, 6.0, it * 72.0) }
        val candidates = best + List(5) { poi(it + 5, 6.0, it * 72.0 + 1) }
        val target = RoutePlanner().plan(startLat, startLon, best, 5, targetRoadKm = 50.0).estimatedRoadKm
        val route = RoutePlanner(Random(3)).plan(startLat, startLon, candidates, 5, targetRoadKm = target)
        assertEquals(candidates.take(5).map { it.id }.toSet(), route.stops.map { it.id }.toSet())
    }

    /** All [k]-element index subsets of 0 until [n]. */
    private fun subsets(n: Int, k: Int): List<List<Int>> =
        if (k == 0) listOf(emptyList())
        else (k - 1 until n).flatMap { last -> subsets(last, k - 1).map { it + last } }

    @Test
    fun usesAllCandidatesWhenThereAreNoMore() {
        val candidates = randomCandidates(3, Random(5))
        val route = RoutePlanner().plan(startLat, startLon, candidates, 5, targetRoadKm = 50.0)
        assertEquals(3, route.stops.size)
    }
}
