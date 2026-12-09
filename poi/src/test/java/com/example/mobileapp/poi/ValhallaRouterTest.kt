package com.example.mobileapp.poi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.json.JSONObject

class ValhallaRouterTest {

    @Test
    fun decodesPolyline6() {
        // Reference example of the Google polyline algorithm (precision 5 "_p~iF~ps|U_ulLnnqC_mqNvxq`@"),
        // which decodes to (38.5, -120.2), (40.7, -120.95), (43.252, -126.453) with precision 5;
        // at precision 6 the same string means values 10× smaller.
        val points = ValhallaRouter.decodePolyline6("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        val expected = listOf(3.85 to -12.02, 4.07 to -12.095, 4.3252 to -12.6453)
        assertEquals(expected.size, points.size)
        points.zip(expected).forEach { (actual, wanted) ->
            assertEquals(wanted.first, actual.first, 1e-9)
            assertEquals(wanted.second, actual.second, 1e-9)
        }
    }

    @Test
    fun buildsRoundTripRequestWithVehicleCosting() {
        val start = 50.0 to 20.0
        val request = ValhallaRouter.buildRequest(listOf(start, 50.1 to 20.1, start), TravelMode.BICYCLE)
        val locations = request.getJSONArray("locations")
        assertEquals(3, locations.length())
        assertEquals(50.1, locations.getJSONObject(1).getDouble("lat"), 0.0)
        assertEquals("break", locations.getJSONObject(2).getString("type"))
        assertEquals("bicycle", request.getString("costing"))
        assertEquals("Hybrid", request.getJSONObject("costing_options").getJSONObject("bicycle").getString("bicycle_type"))
        assertEquals("kilometers", request.getString("units"))
        assertEquals("motorcycle", ValhallaRouter.costing(TravelMode.MOTORCYCLE))
        // Default preferences: Valhalla's own costing, no options.
        val plain = ValhallaRouter.buildRequest(listOf(start, 50.1 to 20.1, start), TravelMode.CAR, scenic = false)
        assertEquals("auto", plain.getString("costing"))
        assertFalse(plain.has("costing_options"))
        assertEquals("auto", ValhallaRouter.costing(TravelMode.CAR))
    }

    @Test
    fun joinsLegsWithoutDuplicatingSharedPoints() {
        // Leg 1: (38.5, -120.2) → (40.7, -120.95); leg 2 starts at its end point.
        val leg1 = "_izlhA~rlgdF_{geC~ywl@"
        val leg2 = "_ecslA~meueF_kwzCn`{nI"
        val json = JSONObject()
            .put("trip", JSONObject()
                .put("legs", org.json.JSONArray()
                    .put(JSONObject().put("shape", leg1))
                    .put(JSONObject().put("shape", leg2)))
                .put("summary", JSONObject().put("length", 12.5).put("time", 900.0)))
            .toString()
        val route = ValhallaRouter.parseResponse(json)
        assertEquals(12.5, route.lengthKm, 0.0)
        assertEquals(900.0, route.durationSeconds, 0.0)
        assertEquals(ValhallaRouter.decodePolyline6(leg1).size + ValhallaRouter.decodePolyline6(leg2).size - 1, route.points.size)
        assertEquals(route.points.size, route.points.distinct().size)
    }
}
