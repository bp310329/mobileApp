package com.example.mobileapp.ui.route

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mobileapp.R
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import kotlinx.coroutines.launch

/**
 * Normal mode: shows which step of route generation is running, without details. Closes itself
 * once a route along roads is ready; on failure shows a short message instead. "Cancel" stops
 * the generation.
 */
class RouteProgressSheet : BottomSheetDialogFragment(R.layout.sheet_route_progress) {

    private val viewModel by lazy { ViewModelProvider(requireActivity())[RouteViewModel::class.java] }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val indicator = view.findViewById<View>(R.id.progressIndicator)
        val message = view.findViewById<TextView>(R.id.progressMessage)
        val button = view.findViewById<Button>(R.id.progressButton)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.poiSearch.collect { state ->
                    when (val progress = state.progress()) {
                        RouteProgress.None, RouteProgress.Ready -> dismissAllowingStateLoss()
                        is RouteProgress.Working -> {
                            indicator.isVisible = true
                            message.setText(progress.message)
                            button.setText(R.string.progress_cancel)
                            button.setOnClickListener {
                                viewModel.cancelSearch()
                                dismiss()
                            }
                        }
                        is RouteProgress.Error -> {
                            indicator.isVisible = false
                            message.setText(progress.message)
                            button.setText(R.string.progress_close)
                            button.setOnClickListener { dismiss() }
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val TAG = "RouteProgressSheet"
    }
}
