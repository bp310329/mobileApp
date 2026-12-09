package com.example.mobileapp.ui.route

import android.content.Context
import com.example.mobileapp.R
import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.poi.RoutePlanner
import java.util.Locale

/**
 * Two-line description of a planned route, e.g.
 * "Route · 5 stops · ≈ 48.7 km by road" / "37.5 km straight × 1.3 · target 50 km (−3 %)".
 */
fun Context.routeSummary(route: PlannedRoute): String =
    getString(R.string.route_summary_title, route.stops.size, km(route.estimatedRoadKm)) + "\n" +
        getString(
            R.string.route_summary_details,
            km(route.straightLengthKm),
            String.format(Locale.getDefault(), "%.1f", RoutePlanner.ROAD_FACTOR),
            String.format(Locale.getDefault(), "%.0f", route.targetRoadKm),
            String.format(Locale.getDefault(), "%+.0f %%", route.lengthDeviation * 100),
        )

private fun km(value: Double) = String.format(Locale.getDefault(), "%.1f", value)
