package com.example.mobileapp.ui.route

import android.content.Context
import androidx.annotation.StringRes
import com.example.mobileapp.R
import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.poi.RoadRoute
import com.example.mobileapp.ui.route.RouteViewModel.PoiSearchState
import com.example.mobileapp.ui.route.RouteViewModel.PoiSelectionState
import com.example.mobileapp.ui.route.RouteViewModel.RoadRouteState
import java.util.Locale
import kotlin.math.roundToInt

/** Route generation as the progress sheet presents it: one step at a time, no details. */
sealed interface RouteProgress {
    /** Nothing generated / generation cancelled. */
    data object None : RouteProgress
    data class Working(@StringRes val message: Int) : RouteProgress
    data class Error(@StringRes val message: Int) : RouteProgress
    /** At least one route along roads is ready. */
    data object Ready : RouteProgress
}

fun PoiSearchState.progress(): RouteProgress = when (this) {
    PoiSearchState.Idle -> RouteProgress.None
    is PoiSearchState.Searching -> RouteProgress.Working(R.string.progress_searching)
    is PoiSearchState.Failed -> RouteProgress.Error(R.string.progress_error_search)
    is PoiSearchState.Done -> when {
        selection is PoiSelectionState.Selecting -> RouteProgress.Working(R.string.progress_choosing)
        !planningFinished -> RouteProgress.Working(R.string.progress_planning)
        routes.isEmpty() -> RouteProgress.Error(R.string.progress_error_no_places)
        roadRoutes.any { it is RoadRouteState.Loading } -> RouteProgress.Working(R.string.progress_roads)
        roadReadyIndices().isEmpty() -> RouteProgress.Error(R.string.progress_error_roads)
        else -> RouteProgress.Ready
    }
}

/** Indices (into [PoiSearchState.Done.routes]) of the routes computed along roads; only these are shown. */
fun PoiSearchState.Done.roadReadyIndices(): List<Int> =
    routes.indices.filter { roadRoutes.getOrNull(it) is RoadRouteState.Ready }

fun PoiSearchState.Done.roadRouteAt(index: Int): RoadRoute? =
    (roadRoutes.getOrNull(index) as? RoadRouteState.Ready)?.route

/** Route card text: "5 stops · 52.3 km · 1 h 12 min", or "<name> · 23.4 km · 35 min" for one stop. */
fun Context.routeHeadline(route: PlannedRoute, road: RoadRoute): String {
    val length = km(road.lengthKm)
    val duration = duration(road.durationSeconds)
    val single = route.stops.singleOrNull()
    return if (single != null) {
        getString(R.string.route_headline_single, single.name ?: getString(R.string.poi_unnamed), length, duration)
    } else {
        getString(R.string.route_headline, route.stops.size, length, duration)
    }
}

/** Route chip label: "2 · 52.3 km" (chip [position] + 1), or "<name> · 12.3 km" for a single-stop route. */
fun Context.routeChoiceLabel(position: Int, route: PlannedRoute, road: RoadRoute): String {
    val length = km(road.lengthKm)
    val single = route.stops.singleOrNull()
    return if (single != null) {
        getString(R.string.route_choice_single, single.name ?: getString(R.string.poi_unnamed), length)
    } else {
        getString(R.string.route_choice, position + 1, length)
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
