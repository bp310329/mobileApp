package com.example.mobileapp.ui.route

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.mobileapp.R
import com.example.mobileapp.ui.route.RouteViewModel.PoiSearchState
import com.example.mobileapp.ui.route.RouteViewModel.PoiSelectionState
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

/**
 * Normal mode: the stops of the chosen route in visiting order, each with its name and the AI's
 * short description of it. Follows route switches while open.
 */
class RouteStopsSheet : BottomSheetDialogFragment(R.layout.sheet_route_stops) {

    private val viewModel by lazy { ViewModelProvider(requireActivity())[RouteViewModel::class.java] }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val summary = view.findViewById<TextView>(R.id.routeStopsSummary)
        val adapter = StopAdapter()
        view.findViewById<RecyclerView>(R.id.routeStopsList).adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.poiSearch.collect { state ->
                    val done = state as? PoiSearchState.Done
                    val route = done?.route
                    val road = done?.roadRouteAt(done.selectedRoute)
                    if (route == null || road == null) {
                        dismissAllowingStateLoss()
                        return@collect
                    }
                    summary.text = requireContext().routeHeadline(route, road)
                    val reasons = (done.selection as? PoiSelectionState.Selected)?.selection?.reasons.orEmpty()
                    adapter.submitList(
                        route.stops.mapIndexed { index, poi ->
                            StopRow(
                                id = poi.id,
                                number = index + 1,
                                name = poi.name ?: getString(R.string.poi_unnamed),
                                // The AI's reason; the map's own description when the AI step didn't run.
                                description = reasons[poi.id]?.takeIf { it.isNotBlank() } ?: poi.description,
                            )
                        }
                    )
                }
            }
        }
    }

    private data class StopRow(val id: String, val number: Int, val name: String, val description: String?)

    private class StopAdapter : ListAdapter<StopRow, StopAdapter.ViewHolder>(Diff) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ViewHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.item_route_stop, parent, false)
        )

        override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(getItem(position))

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val number: TextView = view.findViewById(R.id.stopNumber)
            private val name: TextView = view.findViewById(R.id.stopName)
            private val description: TextView = view.findViewById(R.id.stopDescription)

            fun bind(row: StopRow) {
                number.text = row.number.toString()
                name.text = row.name
                description.text = row.description
                description.isVisible = !row.description.isNullOrBlank()
            }
        }

        private object Diff : DiffUtil.ItemCallback<StopRow>() {
            override fun areItemsTheSame(old: StopRow, new: StopRow) = old.id == new.id
            override fun areContentsTheSame(old: StopRow, new: StopRow) = old == new
        }
    }

    companion object {
        const val TAG = "RouteStopsSheet"
    }
}
