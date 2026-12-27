package com.example.mobileapp.device

import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.ui.route.RouteSettings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wire format of a route sent to the connected device: one line of UTF-8 JSON ending in `\n`, so
 * the receiver can read messages line by line. Example (pretty-printed here; sent on one line):
 *
 * ```
 * {
 *   "type": "route",
 *   "version": 1,
 *   "vehicle": "motorcycle",          // "car" | "motorcycle" | "bike"
 *   "scenicRoads": true,
 *   "start": {"lat": 52.2297, "lon": 21.0122},
 *   "pois": [
 *     {"order": 1, "id": "node/123", "name": "Castle", "category": "historic=castle",
 *      "lat": 52.1, "lon": 21.2}
 *   ]
 * }
 * ```
 *
 * The route is a round trip: it starts at `start`, visits `pois` in `order`, and returns to
 * `start`. `name` is `null` for unnamed places.
 */
object RouteMessage {

    const val VERSION = 1

    fun encode(route: PlannedRoute, settings: RouteSettings): ByteArray =
        (toJson(route, settings).toString() + "\n").toByteArray(Charsets.UTF_8)

    fun toJson(route: PlannedRoute, settings: RouteSettings): JSONObject = JSONObject().apply {
        put("type", "route")
        put("version", VERSION)
        put("vehicle", settings.vehicle.name.lowercase())
        put("scenicRoads", settings.scenicRoads)
        put("start", point(route.startLatitude, route.startLongitude))
        put("pois", JSONArray().apply {
            route.stops.forEachIndexed { index, poi ->
                put(point(poi.latitude, poi.longitude).apply {
                    put("order", index + 1)
                    put("id", poi.id)
                    put("name", poi.name ?: JSONObject.NULL)
                    put("category", poi.category)
                })
            }
        })
    }

    private fun point(latitude: Double, longitude: Double) = JSONObject().apply {
        put("lat", latitude)
        put("lon", longitude)
    }
}
