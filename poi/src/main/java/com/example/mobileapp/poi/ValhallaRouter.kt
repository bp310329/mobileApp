package com.example.mobileapp.poi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder

/** What the road route is computed for; decides which roads are allowed and preferred. */
enum class TravelMode { CAR, MOTORCYCLE, BICYCLE }

/** A route along real roads, for display only (no turn-by-turn instructions). */
data class RoadRoute(
    /** Shape of the whole route as latitude to longitude, start → stops → start. */
    val points: List<Pair<Double, Double>>,
    val lengthKm: Double,
    val durationSeconds: Double,
)

class RoutingException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * Computes [RoadRoute]s with the Valhalla engine hosted by Stadia Maps
 * (`POST https://api.stadiamaps.com/route/v1`).
 *
 * Costing per [TravelMode]: with `scenic` preferences it is tuned for recreational trips (cars and
 * motorcycles avoid motorways where reasonable, bicycles prefer cycleways and quiet roads);
 * without them Valhalla's default costing for the vehicle is used.
 */
class ValhallaRouter(
    private val apiKey: String,
    private val endpoint: String = DEFAULT_ENDPOINT,
) {

    /**
     * Route through [stops] (latitude to longitude) in the given order and back to the start;
     * the first element is the start.
     *
     * @param scenic use the recreational costing options instead of Valhalla's defaults.
     * @throws RoutingException on missing key, network, HTTP or parsing errors, or when no route exists.
     */
    suspend fun route(
        start: Pair<Double, Double>,
        stops: List<Pair<Double, Double>>,
        mode: TravelMode,
        scenic: Boolean = true,
    ): RoadRoute {
        if (apiKey.isBlank()) {
            throw RoutingException("Stadia Maps API key missing: add STADIA_API_KEY to local.properties")
        }
        val body = buildRequest(listOf(start) + stops + listOf(start), mode, scenic).toString()
        var attempt = 0
        while (true) {
            try {
                return parseResponse(runInterruptible(Dispatchers.IO) { post(body) })
            } catch (e: ServerBusyException) {
                if (attempt >= RETRY_DELAYS_MS.size) throw RoutingException(e.message!!, e)
                delay(RETRY_DELAYS_MS[attempt++])
            }
        }
    }

    /** HTTP 502/503/504: temporary; worth retrying. (429 means the monthly credits are used up.) */
    private class ServerBusyException(message: String) : IOException(message)

    private fun post(body: String): String {
        val url = "$endpoint?api_key=" + URLEncoder.encode(apiKey, "UTF-8")
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: IOException) {
            throw RoutingException("Can't connect to Stadia Maps", e)
        }
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val detail = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?.let(::errorMessage)
            val message = when (code) {
                401, 403 -> "Stadia Maps rejected the API key (HTTP $code)"
                429 -> "Stadia Maps usage limit reached (HTTP 429)"
                else -> "Routing error: HTTP $code"
            } + (detail?.let { " – ${it.take(200)}" } ?: "")
            throw if (code in 502..504) ServerBusyException(message) else RoutingException(message)
        } catch (e: SocketTimeoutException) {
            throw RoutingException("Stadia Maps didn't answer within ${READ_TIMEOUT_MS / 1000} s", e)
        } catch (e: IOException) {
            if (e is RoutingException || e is ServerBusyException) throw e
            throw RoutingException("Routing request failed: ${e.javaClass.simpleName} ${e.message.orEmpty()}", e)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://api.stadiamaps.com/route/v1"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private val RETRY_DELAYS_MS = longArrayOf(1_000, 3_000)

        /** Valhalla costing model name for [mode]. */
        internal fun costing(mode: TravelMode) = when (mode) {
            TravelMode.CAR -> "auto"
            TravelMode.MOTORCYCLE -> "motorcycle"
            TravelMode.BICYCLE -> "bicycle"
        }

        /** Costing options (0 = avoid, 1 = prefer) for recreational trips. */
        private fun scenicCostingOptions(mode: TravelMode) = when (mode) {
            TravelMode.CAR -> JSONObject().put("use_highways", 0.3).put("use_tolls", 0.5)
            TravelMode.MOTORCYCLE -> JSONObject().put("use_highways", 0.2).put("use_tolls", 0.5).put("use_trails", 0.0)
            TravelMode.BICYCLE -> JSONObject().put("bicycle_type", "Hybrid").put("use_roads", 0.3).put("use_hills", 0.5)
        }

        /**
         * Valhalla route request through [locations] (latitude to longitude) in order. Every
         * location is a `break` (the route really reaches it); no turn-by-turn narrative.
         * Costing options are only sent when [scenic].
         */
        internal fun buildRequest(locations: List<Pair<Double, Double>>, mode: TravelMode, scenic: Boolean = true): JSONObject {
            require(locations.size >= 2) { "A route needs at least two locations" }
            require(locations.size <= MAX_LOCATIONS) { "At most $MAX_LOCATIONS locations, got ${locations.size}" }
            val costing = costing(mode)
            return JSONObject()
                .put("locations", JSONArray().apply {
                    locations.forEach { (lat, lon) -> put(JSONObject().put("lat", lat).put("lon", lon).put("type", "break")) }
                })
                .put("costing", costing)
                .put("units", "kilometers")
                .put("directions_type", "none")
                .apply { if (scenic) put("costing_options", JSONObject().put(costing, scenicCostingOptions(mode))) }
        }

        /** Joins the legs of a Valhalla response into one [RoadRoute]. */
        internal fun parseResponse(json: String): RoadRoute = try {
            val trip = JSONObject(json).getJSONObject("trip")
            val legs = trip.getJSONArray("legs")
            val points = ArrayList<Pair<Double, Double>>()
            for (i in 0 until legs.length()) {
                val leg = decodePolyline6(legs.getJSONObject(i).getString("shape"))
                // Each leg starts where the previous one ended.
                points += if (points.isNotEmpty() && leg.firstOrNull() == points.last()) leg.drop(1) else leg
            }
            val summary = trip.getJSONObject("summary")
            RoadRoute(points, lengthKm = summary.getDouble("length"), durationSeconds = summary.getDouble("time"))
        } catch (e: JSONException) {
            throw RoutingException("Unreadable routing response", e)
        }

        /** Google encoded polyline with 6 decimal places (Valhalla's format) → latitude to longitude. */
        internal fun decodePolyline6(encoded: String): List<Pair<Double, Double>> {
            val points = ArrayList<Pair<Double, Double>>()
            var index = 0
            var lat = 0L
            var lon = 0L
            fun next(): Long {
                var result = 0L
                var shift = 0
                while (true) {
                    val b = encoded[index++].code - 63
                    result = result or ((b and 0x1f).toLong() shl shift)
                    shift += 5
                    if (b < 0x20) break
                }
                return if (result and 1L != 0L) (result shr 1).inv() else result shr 1
            }
            while (index < encoded.length) {
                lat += next()
                lon += next()
                points += lat / 1e6 to lon / 1e6
            }
            return points
        }

        private fun errorMessage(body: String): String? = try {
            JSONObject(body).let { it.optString("error").ifBlank { it.optString("message") } }.takeIf { it.isNotBlank() }
        } catch (e: JSONException) {
            null
        }

        /** Stadia Maps' limit per route request. */
        const val MAX_LOCATIONS = 50
    }
}
