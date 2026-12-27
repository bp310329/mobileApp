package com.example.mobileapp.device

import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.poi.Poi
import com.example.mobileapp.poi.PoiClass
import com.example.mobileapp.ui.route.RouteSettings
import com.example.mobileapp.ui.route.Vehicle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteMessageTest {

    private fun poi(id: String, name: String?, lat: Double, lon: Double) = Poi(
        id = id,
        name = name,
        category = "historic=castle",
        description = null,
        latitude = lat,
        longitude = lon,
        poiClass = PoiClass.entries.first(),
        tags = emptyMap(),
    )

    private val route = PlannedRoute(
        startLatitude = 52.0,
        startLongitude = 21.0,
        stops = listOf(poi("node/1", "Zamek \"Stary\"", 52.1, 21.1), poi("way/2", null, 52.2, 21.2)),
        straightLengthKm = 30.0,
        estimatedRoadKm = 40.0,
        targetRoadKm = 40.0,
    )

    @Test
    fun encodesOneNewlineTerminatedJsonLine() {
        val bytes = RouteMessage.encode(route, RouteSettings(vehicle = Vehicle.MOTORCYCLE, scenicRoads = true))
        val text = bytes.toString(Charsets.UTF_8)
        assertTrue(text.endsWith("\n"))
        assertEquals(1, text.count { it == '\n' })

        val json = JSONObject(text.trim())
        assertEquals("route", json.getString("type"))
        assertEquals(RouteMessage.VERSION, json.getInt("version"))
        assertEquals("motorcycle", json.getString("vehicle"))
        assertEquals(true, json.getBoolean("scenicRoads"))
        assertEquals(52.0, json.getJSONObject("start").getDouble("lat"), 0.0)
        assertEquals(21.0, json.getJSONObject("start").getDouble("lon"), 0.0)
    }

    @Test
    fun keepsStopOrderAndDetails() {
        val pois = RouteMessage.toJson(route, RouteSettings(vehicle = Vehicle.BIKE, scenicRoads = false))
            .getJSONArray("pois")
        assertEquals(2, pois.length())

        val first = pois.getJSONObject(0)
        assertEquals(1, first.getInt("order"))
        assertEquals("node/1", first.getString("id"))
        assertEquals("Zamek \"Stary\"", first.getString("name"))
        assertEquals("historic=castle", first.getString("category"))
        assertEquals(52.1, first.getDouble("lat"), 0.0)
        assertEquals(21.1, first.getDouble("lon"), 0.0)

        val second = pois.getJSONObject(1)
        assertEquals(2, second.getInt("order"))
        assertTrue(second.isNull("name"))
    }

    @Test
    fun encodesSettings() {
        val json = RouteMessage.toJson(route, RouteSettings(vehicle = Vehicle.CAR, scenicRoads = false))
        assertEquals("car", json.getString("vehicle"))
        assertEquals(false, json.getBoolean("scenicRoads"))
    }
}
