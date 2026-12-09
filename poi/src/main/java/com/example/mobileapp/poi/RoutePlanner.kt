package com.example.mobileapp.poi

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.random.Random

/**
 * A round trip from the start through [stops] and back, measured along straight lines.
 *
 * @property stops the POIs in visiting order.
 * @property straightLengthKm length of the straight-line loop start → stops → start.
 * @property estimatedRoadKm [straightLengthKm] × [RoutePlanner.ROAD_FACTOR]: the expected length
 *   of a real road route through the same stops.
 * @property targetRoadKm the route length the user asked for.
 */
data class PlannedRoute(
    val startLatitude: Double,
    val startLongitude: Double,
    val stops: List<Poi>,
    val straightLengthKm: Double,
    val estimatedRoadKm: Double,
    val targetRoadKm: Double,
) {
    /** Relative difference between [estimatedRoadKm] and [targetRoadKm], e.g. -0.04 = 4 % short. */
    val lengthDeviation: Double get() = (estimatedRoadKm - targetRoadKm) / targetRoadKm

    /** 1-based position of the POI on the route, or `null` when it isn't a stop. */
    fun stopNumberOf(poi: Poi): Int? = stops.indexOfFirst { it.id == poi.id }.takeIf { it >= 0 }?.plus(1)
}

/**
 * Chooses which of the ranked candidates a round trip visits, and in what order, so that the loop
 * has about the requested length while preferring better-ranked POIs.
 *
 * Roads are longer than straight lines, so the straight-line loop aims at the requested length
 * divided by [ROAD_FACTOR].
 *
 * Search (local search with simulated annealing):
 * 1. Start with the best-ranked `stopCount` candidates.
 * 2. Repeatedly swap one stop for a candidate that isn't on the route. Keep the swap when the
 *    score improves; sometimes also keep a worse one (less often as the search cools down) so
 *    the search doesn't get stuck. Remember the best route seen.
 * 3. Repeat the search [RESTARTS] times, later runs starting from random stop sets.
 * 4. During the search each stop set is ordered with cheapest insertion + 2-opt (fast, near-optimal);
 *    the final route is put in the exact shortest order (Held–Karp).
 *
 * Score = length error + [RANK_WEIGHT] × average rank, where length error is the relative
 * difference to the target, counted [OUT_OF_TOLERANCE_WEIGHT] times extra beyond [TOLERANCE].
 */
class RoutePlanner(private val random: Random = Random.Default) {

    /**
     * The best route; see [planRoutes] for alternatives.
     *
     * @param candidates POIs ranked best first (e.g. the AI's picks).
     * @param stopCount how many POIs the route visits; all candidates are used when there are no more.
     * @param targetRoadKm the route length the user asked for.
     */
    fun plan(
        startLatitude: Double,
        startLongitude: Double,
        candidates: List<Poi>,
        stopCount: Int,
        targetRoadKm: Double,
    ): PlannedRoute {
        val problem = Problem(startLatitude, startLongitude, candidates, stopCount, targetRoadKm)
        return problem.toRoute(problem.search(initial = problem.topRanked()) { 0.0 })
    }

    /**
     * The best route followed by alternatives the user can choose from, best first.
     *
     * - One stop: a route to each candidate (up to [SINGLE_STOP_CHOICES]), whatever its length.
     * - More stops: up to [MAX_ALTERNATIVES] more routes. Each shares at most half of its stops
     *   with every earlier route, and only routes within ±[TOLERANCE] of the target length are
     *   offered, so there may be none.
     *
     * Parameters as in [plan].
     */
    fun planRoutes(
        startLatitude: Double,
        startLongitude: Double,
        candidates: List<Poi>,
        stopCount: Int,
        targetRoadKm: Double,
    ): List<PlannedRoute> {
        val problem = Problem(startLatitude, startLongitude, candidates, stopCount, targetRoadKm)
        if (problem.n == 1) {
            return (1..problem.m)
                .map { intArrayOf(it) }
                .sortedBy { problem.evaluate(it) }
                .take(SINGLE_STOP_CHOICES)
                .map(problem::toRoute)
        }

        val chosen = mutableListOf(problem.search(initial = problem.topRanked()) { 0.0 })
        val maxShared = problem.n / 2
        fun excessShared(stops: IntArray) = chosen.sumOf { route ->
            maxOf(0, stops.count { it in route } - maxShared)
        }
        repeat(MAX_ALTERNATIVES) {
            // Not enough other candidates left to differ from every chosen route by half.
            if (problem.m <= problem.n) return@repeat
            val alternative = problem.search(initial = null) { SHARED_STOP_PENALTY * excessShared(it) }
            if (excessShared(alternative) > 0) return@repeat
            chosen += alternative
        }
        val routes = chosen.map(problem::toRoute)
        return listOf(routes.first()) + routes.drop(1).filter { abs(it.lengthDeviation) <= TOLERANCE }
    }

    /** Distances and scoring for one planning request. Index 0 = start, 1..m = candidates[0..m-1]. */
    private inner class Problem(
        val startLatitude: Double,
        val startLongitude: Double,
        val candidates: List<Poi>,
        stopCount: Int,
        val targetRoadKm: Double,
    ) {
        init {
            require(candidates.isNotEmpty()) { "No candidates to plan a route through" }
            require(stopCount >= 1) { "stopCount must be at least 1" }
            require(stopCount <= MAX_STOPS) { "At most $MAX_STOPS stops supported, got $stopCount" }
        }

        val n = minOf(stopCount, candidates.size)
        val m = candidates.size
        private val targetStraight = targetRoadKm / ROAD_FACTOR
        private val points = listOf(startLatitude to startLongitude) + candidates.map { it.latitude to it.longitude }
        val dist = Array(m + 1) { i ->
            DoubleArray(m + 1) { j ->
                haversineKm(points[i].first, points[i].second, points[j].first, points[j].second)
            }
        }

        /** Rank 0 (best) .. 1 (worst). */
        private fun rankOf(candidate: Int) = if (m == 1) 0.0 else (candidate - 1).toDouble() / (m - 1)

        private fun score(length: Double, stops: IntArray): Double {
            val error = abs(length - targetStraight) / targetStraight
            val lengthPenalty = error + maxOf(0.0, error - TOLERANCE) * OUT_OF_TOLERANCE_WEIGHT
            return lengthPenalty + RANK_WEIGHT * stops.sumOf { rankOf(it) } / stops.size
        }

        fun evaluate(stops: IntArray) = score(tourLength(heuristicTour(stops, dist), dist), stops)

        /** The best-ranked [n] candidates. */
        fun topRanked() = IntArray(n) { it + 1 }

        /**
         * Simulated annealing over stop sets, minimising score + [penalty]. The first run starts
         * from [initial] (random when `null`), later ones from random sets.
         */
        fun search(initial: IntArray?, penalty: (IntArray) -> Double): IntArray {
            fun total(stops: IntArray) = evaluate(stops) + penalty(stops)
            fun randomSet() = (1..m).shuffled(random).take(n).toIntArray()

            var best = initial ?: randomSet()
            var bestScore = total(best)
            if (m == n) return best

            for (run in 0 until RESTARTS) {
                var current = if (run == 0) best else randomSet()
                var currentScore = total(current)
                for (iteration in 0 until ITERATIONS_PER_RUN) {
                    val progress = iteration.toDouble() / ITERATIONS_PER_RUN
                    val temperature = START_TEMPERATURE * exp(ln(END_TEMPERATURE / START_TEMPERATURE) * progress)

                    val outside = (1..m).filter { it !in current }
                    val candidate = current.copyOf().apply { this[random.nextInt(n)] = outside.random(random) }
                    val candidateScore = total(candidate)

                    val delta = candidateScore - currentScore
                    if (delta <= 0 || random.nextDouble() < exp(-delta / temperature)) {
                        current = candidate
                        currentScore = candidateScore
                        if (currentScore < bestScore) {
                            best = current
                            bestScore = currentScore
                        }
                    }
                }
            }
            return best
        }

        /** [stops] in the exact shortest order. */
        fun toRoute(stops: IntArray): PlannedRoute {
            val tour = exactTour(stops, dist)
            val straight = tourLength(tour, dist)
            return PlannedRoute(
                startLatitude = startLatitude,
                startLongitude = startLongitude,
                stops = tour.map { candidates[it - 1] },
                straightLengthKm = straight,
                estimatedRoadKm = straight * ROAD_FACTOR,
                targetRoadKm = targetRoadKm,
            )
        }
    }

    companion object {
        /** Real roads are about this much longer than the straight line between the same points. */
        const val ROAD_FACTOR = 1.3
        /** Held–Karp is exponential in the stop count; 10 stops = ~100k steps. */
        const val MAX_STOPS = 12
        /** With one stop, the user can choose among this many routes (= the AI's picks). */
        const val SINGLE_STOP_CHOICES = PoiSearchParams.SELECTED_PER_REQUESTED_POI
        /** With more stops, up to this many routes besides the best one. */
        const val MAX_ALTERNATIVES = 2

        /** Score cost of each stop an alternative shares beyond half of its stops with an earlier route. */
        private const val SHARED_STOP_PENALTY = 10.0

        /** Length deviation that is acceptable (±10 %); beyond it, deviation costs much more. */
        private const val TOLERANCE = 0.10
        private const val OUT_OF_TOLERANCE_WEIGHT = 5.0
        /** Using the worst instead of the best candidates costs as much as a 20 % length error. */
        private const val RANK_WEIGHT = 0.2

        /** Independent searches; the best route of all wins. */
        private const val RESTARTS = 6
        private const val ITERATIONS_PER_RUN = 2_000
        private const val START_TEMPERATURE = 0.3
        private const val END_TEMPERATURE = 0.0005

        /** Loop length start(0) → tour → start(0). */
        internal fun tourLength(tour: IntArray, dist: Array<DoubleArray>): Double {
            var length = 0.0
            var previous = 0
            for (stop in tour) {
                length += dist[previous][stop]
                previous = stop
            }
            return length + dist[previous][0]
        }

        /** Near-optimal visiting order of [stops]: cheapest insertion, then 2-opt. */
        internal fun heuristicTour(stops: IntArray, dist: Array<DoubleArray>): IntArray {
            // Cheapest insertion into the loop 0 → … → 0.
            val tour = ArrayList<Int>(stops.size)
            for (stop in stops) {
                var bestPosition = 0
                var bestCost = Double.MAX_VALUE
                for (position in 0..tour.size) {
                    val before = if (position == 0) 0 else tour[position - 1]
                    val after = if (position == tour.size) 0 else tour[position]
                    val cost = dist[before][stop] + dist[stop][after] - dist[before][after]
                    if (cost < bestCost) {
                        bestCost = cost
                        bestPosition = position
                    }
                }
                tour.add(bestPosition, stop)
            }
            // 2-opt over the closed loop, start fixed at both ends.
            val loop = IntArray(tour.size + 2).also { for (i in tour.indices) it[i + 1] = tour[i] }
            var improved = true
            while (improved) {
                improved = false
                for (i in 1 until loop.size - 2) for (j in i + 1 until loop.size - 1) {
                    val a = loop[i - 1]; val b = loop[i]; val c = loop[j]; val d = loop[j + 1]
                    if (dist[a][c] + dist[b][d] < dist[a][b] + dist[c][d] - 1e-9) {
                        loop.reverse(i, j + 1)
                        improved = true
                    }
                }
            }
            return loop.copyOfRange(1, loop.size - 1)
        }

        /** Exact shortest visiting order of [stops] (Held–Karp dynamic programming). */
        internal fun exactTour(stops: IntArray, dist: Array<DoubleArray>): IntArray {
            val k = stops.size
            if (k <= 2) return stops.copyOf() // a loop through ≤ 2 stops has the same length either way
            val full = (1 shl k) - 1
            // cost[mask][j]: shortest path from start through the stops in mask, ending at stop j.
            val cost = Array(1 shl k) { DoubleArray(k) { Double.MAX_VALUE } }
            val parent = Array(1 shl k) { IntArray(k) { -1 } }
            for (j in 0 until k) cost[1 shl j][j] = dist[0][stops[j]]
            for (mask in 1..full) for (j in 0 until k) {
                val here = cost[mask][j]
                if (here == Double.MAX_VALUE || mask and (1 shl j) == 0) continue
                for (next in 0 until k) {
                    if (mask and (1 shl next) != 0) continue
                    val nextMask = mask or (1 shl next)
                    val value = here + dist[stops[j]][stops[next]]
                    if (value < cost[nextMask][next]) {
                        cost[nextMask][next] = value
                        parent[nextMask][next] = j
                    }
                }
            }
            var last = (0 until k).minBy { cost[full][it] + dist[stops[it]][0] }
            var mask = full
            val order = IntArray(k)
            for (position in k - 1 downTo 0) {
                order[position] = stops[last]
                val previous = parent[mask][last]
                mask = mask xor (1 shl last)
                last = previous
            }
            return order
        }
    }
}
