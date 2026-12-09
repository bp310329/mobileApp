package com.example.mobileapp.ui.route

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.mobileapp.BuildConfig
import com.example.mobileapp.poi.GeminiPoiSelector
import com.example.mobileapp.poi.OverpassPoiSource
import com.example.mobileapp.poi.PoiQueryException
import com.example.mobileapp.poi.PoiSearchParams
import com.example.mobileapp.poi.PoiSearchResult
import com.example.mobileapp.poi.PoiSearchStage
import com.example.mobileapp.poi.PoiSearcher
import com.example.mobileapp.poi.PoiSelection
import com.example.mobileapp.poi.PoiSelectionException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Activity-scoped route generation state. Survives rotation, so a running POI search (which can
 * take a while on the public Overpass server) isn't restarted.
 *
 * Step 1 prepares candidate POIs, step 2 lets the AI pick the best of them. Next: A-to-A routing.
 */
class RouteViewModel : ViewModel() {

    sealed interface PoiSearchState {
        data object Idle : PoiSearchState
        data class Searching(val params: PoiSearchParams, val stage: PoiSearchStage?, val recentered: Boolean) :
            PoiSearchState
        /** The search finished; [selection] tracks the AI pick that follows it. */
        data class Done(
            val result: PoiSearchResult,
            val originLatitude: Double,
            val originLongitude: Double,
            val selection: PoiSelectionState,
        ) : PoiSearchState
        data class Failed(val message: String?) : PoiSearchState
    }

    sealed interface PoiSelectionState {
        data class Selecting(val count: Int) : PoiSelectionState
        data class Selected(val selection: PoiSelection) : PoiSelectionState
        /** Not more candidates than [count] were found, so there's nothing to choose from. */
        data class Skipped(val count: Int) : PoiSelectionState
        data class Failed(val message: String?) : PoiSelectionState
    }

    private val searcher = PoiSearcher(OverpassPoiSource())
    private val selector = GeminiPoiSelector(BuildConfig.GEMINI_API_KEY, BuildConfig.GEMINI_MODEL)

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
            val done = PoiSearchState.Done(result, latitude, longitude, PoiSelectionState.Selecting(count))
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
        }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        _poiSearch.value = PoiSearchState.Idle
    }

    private companion object {
        const val TAG = "RouteViewModel"
    }
}
