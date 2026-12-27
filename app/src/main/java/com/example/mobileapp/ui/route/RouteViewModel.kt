package com.example.mobileapp.ui.route

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mobileapp.BuildConfig
import com.example.mobileapp.poi.GeminiPoiSelector
import com.example.mobileapp.poi.QleverPoiSource
import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.poi.Poi
import com.example.mobileapp.poi.PoiQueryException
import com.example.mobileapp.poi.PoiSearchParams
import com.example.mobileapp.poi.PoiSearchResult
import com.example.mobileapp.poi.PoiSearchStage
import com.example.mobileapp.poi.PoiSearcher
import com.example.mobileapp.poi.PoiSelection
import com.example.mobileapp.poi.PoiSelectionException
import com.example.mobileapp.poi.RoadRoute
import com.example.mobileapp.poi.RoutePlanner
import com.example.mobileapp.poi.RoutingException
import com.example.mobileapp.poi.TravelMode
import com.example.mobileapp.poi.ValhallaRouter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Activity-scoped route generation state. Survives rotation, so a running POI search (which can
 * take a few seconds) isn't restarted.
 *
 * Step 1 prepares candidate POIs, step 2 lets the AI pick the best of them, step 3 chooses the
 * route's stops among those (straight-line loop of about the requested length), plus alternative
 * routes the user can switch between; step 4 computes each of them along real roads for the
 * chosen vehicle (Valhalla on Stadia Maps). The app only shows routes; there is no navigation.
 */
class RouteViewModel : ViewModel() {

    sealed interface PoiSearchState {
        data object Idle : PoiSearchState
        data class Searching(val params: PoiSearchParams, val stage: PoiSearchStage?, val recentered: Boolean) :
            PoiSearchState
        /**
         * The search finished; [selection] tracks the AI pick that follows it. [routes] are the
         * planned loops once the pick is over (empty before that), best first; [route] is the one
         * the user chose ([selectedRoute]). [roadRoutes] are the same routes along real roads (same
         * order, filled in once routing finishes); [showRoad] says which of the two is displayed.
         * [settings] are the preferences the routes were generated with.
         */
        data class Done(
            val settings: RouteSettings,
            val result: PoiSearchResult,
            val originLatitude: Double,
            val originLongitude: Double,
            val selection: PoiSelectionState,
            val routes: List<PlannedRoute> = emptyList(),
            val selectedRoute: Int = 0,
            val roadRoutes: List<RoadRouteState> = emptyList(),
            val showRoad: Boolean = true,
            /** Route planning is over; [routes] stays empty when there was nothing to plan through. */
            val planningFinished: Boolean = false,
        ) : PoiSearchState {
            val route: PlannedRoute? get() = routes.getOrNull(selectedRoute)
            val roadRoute: RoadRouteState? get() = roadRoutes.getOrNull(selectedRoute)
        }
        data class Failed(val message: String?) : PoiSearchState
    }

    sealed interface PoiSelectionState {
        data class Selecting(val count: Int) : PoiSelectionState
        data class Selected(val selection: PoiSelection) : PoiSelectionState
        /** Not more candidates than [count] were found, so there's nothing to choose from. */
        data class Skipped(val count: Int) : PoiSelectionState
        data class Failed(val message: String?) : PoiSelectionState
    }

    sealed interface RoadRouteState {
        data object Loading : RoadRouteState
        data class Ready(val route: RoadRoute) : RoadRouteState
        data class Failed(val message: String?) : RoadRouteState
    }

    private val searcher = PoiSearcher(QleverPoiSource())
    private val selector = GeminiPoiSelector(BuildConfig.GEMINI_API_KEY, BuildConfig.GEMINI_MODEL)
    private val planner = RoutePlanner()
    private val router = ValhallaRouter(BuildConfig.STADIA_API_KEY)

    private val _poiSearch = MutableStateFlow<PoiSearchState>(PoiSearchState.Idle)
    val poiSearch: StateFlow<PoiSearchState> = _poiSearch.asStateFlow()

    private var searchJob: Job? = null

    fun searchPois(settings: RouteSettings, latitude: Double, longitude: Double) {
        searchJob?.cancel()
        val params = PoiSearchParams.from(settings.lengthKm, settings.poiCount)
        _poiSearch.value = PoiSearchState.Searching(params, stage = null, recentered = false)
        searchJob = viewModelScope.launch {
            val result = try {
                searcher.search(latitude, longitude, params) { stage, recentered ->
                    _poiSearch.value = PoiSearchState.Searching(params, stage, recentered)
                }
            } catch (e: PoiQueryException) {
                Log.w(TAG, "POI search failed", e)
                _poiSearch.value = PoiSearchState.Failed(e.message)
                return@launch
            }
            Log.d(TAG, "POI search for $settings: ${result.pois.size}/${params.targetCount}, " +
                "stage ${result.stage.number}, recentered ${result.recentered}, ${result.requestCount} queries")

            val count = params.selectionCount
            val done = PoiSearchState.Done(settings, result, latitude, longitude, PoiSelectionState.Selecting(count))
            _poiSearch.value = done
            val selection = if (result.pois.size <= count) {
                PoiSelectionState.Skipped(count)
            } else {
                try {
                    val selection = selector.select(result.pois, count, params.minPoiSpacingKm, latitude, longitude)
                    Log.d(TAG, "AI (${selection.model}, ${selection.elapsedMs} ms) picked ${selection.pois.size}/$count, " +
                        "${selection.closePairCount} pairs closer than ${params.minPoiSpacingKm} km")
                    PoiSelectionState.Selected(selection)
                } catch (e: PoiSelectionException) {
                    Log.w(TAG, "AI POI selection failed", e)
                    PoiSelectionState.Failed(e.message)
                }
            }
            _poiSearch.value = done.copy(selection = selection)

            // The route visits the AI's picks (best first); without them, all found POIs (best class first).
            val ranked: List<Poi> = (selection as? PoiSelectionState.Selected)?.selection?.pois ?: result.pois
            if (ranked.isEmpty()) {
                _poiSearch.value = done.copy(selection = selection, planningFinished = true)
                return@launch
            }
            val routes = withContext(Dispatchers.Default) {
                planner.planRoutes(latitude, longitude, ranked, settings.poiCount, settings.lengthKm.toDouble())
            }
            routes.forEachIndexed { i, route ->
                Log.d(TAG, "Route ${i + 1}/${routes.size}: ${route.stops.size} stops, straight ${route.straightLengthKm} km, " +
                    "road ≈ ${route.estimatedRoadKm} km, target ${route.targetRoadKm} km")
            }
            _poiSearch.value = done.copy(
                selection = selection,
                routes = routes,
                roadRoutes = routes.map { RoadRouteState.Loading },
                planningFinished = true,
            )
            routeAlongRoads(routes, settings.vehicle.travelMode(), settings.scenicRoads)
        }
    }

    /** Computes every planned route along real roads, in parallel, storing each as it arrives. */
    private suspend fun routeAlongRoads(routes: List<PlannedRoute>, mode: TravelMode, scenic: Boolean) = coroutineScope {
        routes.forEachIndexed { index, route ->
            launch {
                val result = try {
                    val road = router.route(
                        start = route.startLatitude to route.startLongitude,
                        stops = route.stops.map { it.latitude to it.longitude },
                        mode = mode,
                        scenic = scenic,
                    )
                    Log.d(TAG, "Road route ${index + 1} ($mode, scenic $scenic): ${road.lengthKm} km, ${road.durationSeconds / 60} min " +
                        "(estimated ${route.estimatedRoadKm} km)")
                    RoadRouteState.Ready(road)
                } catch (e: RoutingException) {
                    Log.w(TAG, "Road routing failed for route ${index + 1}", e)
                    RoadRouteState.Failed(e.message)
                }
                _poiSearch.update { state ->
                    if (state is PoiSearchState.Done && state.routes === routes) {
                        state.copy(roadRoutes = state.roadRoutes.toMutableList().also { it[index] = result })
                    } else {
                        state
                    }
                }
            }
        }
    }

    /** Shows the routes along real roads (`true`) or as straight lines between the stops. */
    fun setShowRoad(show: Boolean) {
        _poiSearch.update { state -> if (state is PoiSearchState.Done) state.copy(showRoad = show) else state }
    }

    /** Makes the [index]-th planned route the current one. */
    fun selectRoute(index: Int) {
        _poiSearch.update { state ->
            if (state is PoiSearchState.Done && index in state.routes.indices) state.copy(selectedRoute = index) else state
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        _poiSearch.value = PoiSearchState.Idle
    }

    private companion object {
        const val TAG = "RouteViewModel"

        fun Vehicle.travelMode() = when (this) {
            Vehicle.CAR -> TravelMode.CAR
            Vehicle.MOTORCYCLE -> TravelMode.MOTORCYCLE
            Vehicle.BIKE -> TravelMode.BICYCLE
        }
    }
}
