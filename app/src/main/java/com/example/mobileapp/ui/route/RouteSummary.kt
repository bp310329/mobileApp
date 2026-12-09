package com.example.mobileapp.ui.route

import android.content.Context
import com.example.mobileapp.R
import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.poi.RoutePlanner
import com.example.mobileapp.ui.route.RouteViewModel.RoadRouteState
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Two- or three-line description of a planned route.
 *
 * Along roads ([showRoad] and [road] ready):
 * "Route · 5 stops · 52.3 km · 1 h 12 min" / "Along roads · target 50 km (+5 %) · estimate was 48.7 km".
 *
 * Straight lines (or while the road route is loading / unavailable, with a third line saying so):
 * "Route · 5 stops · 37.5 km in straight lines" / "≈ 48.7 km by road (× 1.3) · target 50 km (−3 %)".
 *
 * A single-stop route is titled with the stop's name.
 */
fun Context.routeSummary(route: PlannedRoute, road: RoadRouteState?, showRoad: Boolean): String {
    val ready = (road as? RoadRouteState.Ready)?.route
    if (showRoad && ready != null) {
        return routeTitle(route, getString(R.string.route_length_road, km(ready.lengthKm), duration(ready.durationSeconds))) +
            "\n" + getString(
                R.string.route_details_road,
                whole(route.targetRoadKm),
                percent((ready.lengthKm - route.targetRoadKm) / route.targetRoadKm),
                km(route.estimatedRoadKm),
            )
    }
    val straight = routeTitle(route, getString(R.string.route_length_straight, km(route.straightLengthKm))) +
        "\n" + getString(
            R.string.route_details_straight,
            km(route.estimatedRoadKm),
            String.format(Locale.getDefault(), "%.1f", RoutePlanner.ROAD_FACTOR),
            whole(route.targetRoadKm),
            percent(route.lengthDeviation),
        )
    if (!showRoad) return straight
    return straight + "\n" + when (road) {
        is RoadRouteState.Failed -> getString(R.string.route_road_failed, road.message)
        else -> getString(R.string.route_road_loading)
    }
}

/** "Route to <name> · <length>" for a single stop, otherwise "Route · N stops · <length>". */
private fun Context.routeTitle(route: PlannedRoute, length: String): String {
    val single = route.stops.singleOrNull()
    return if (single != null) {
        getString(R.string.route_summary_title_single, single.name ?: getString(R.string.poi_unnamed), length)
    } else {
        getString(R.string.route_summary_title, route.stops.size, length)
    }
}

/**
 * Short chip label with the length shown in the current mode: "2 · 52.3 km", or
 * "<name> · 12.3 km" for a single-stop route. Straight-line length while the road route isn't ready.
 */
fun Context.routeChoiceLabel(index: Int, route: PlannedRoute, road: RoadRouteState?, showRoad: Boolean): String {
    val roadKm = (road as? RoadRouteState.Ready)?.route?.lengthKm
    val length = km(if (showRoad && roadKm != null) roadKm else route.straightLengthKm)
    val single = route.stops.singleOrNull()
    return if (single != null) {
        getString(R.string.route_choice_single, single.name ?: getString(R.string.poi_unnamed), length)
    } else {
        getString(R.string.route_choice, index + 1, length)
    }
}

/** "1 h 12 min" or "45 min". */
private fun Context.duration(seconds: Double): String {
    val minutes = (seconds / 60).roundToInt()
    return if (minutes >= 60) {
        getString(R.string.duration_hours_minutes, minutes / 60, minutes % 60)
    } else {
        getString(R.string.duration_minutes, minutes)
    }
}

private fun km(value: Double) = String.format(Locale.getDefault(), "%.1f", value)

private fun whole(value: Double) = String.format(Locale.getDefault(), "%.0f", value)

private fun percent(fraction: Double) = String.format(Locale.getDefault(), "%+.0f %%", fraction * 100)
