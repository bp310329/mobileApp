package com.example.mobileapp

import android.Manifest
import android.content.res.ColorStateList
import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.mobileapp.bluetooth.BluetoothAccess
import com.example.mobileapp.bluetooth.BluetoothConnectionManager
import com.example.mobileapp.device.RouteMessage
import com.example.mobileapp.map.AppMapView
import com.example.mobileapp.map.LocationProvider
import com.example.mobileapp.map.MapPin
import com.example.mobileapp.map.toUserLocation
import com.example.mobileapp.poi.PlannedRoute
import com.example.mobileapp.poi.RoadRoute
import com.example.mobileapp.poi.PoiSearchResult
import com.example.mobileapp.ui.bluetooth.BluetoothDevicesSheet
import com.example.mobileapp.ui.bluetooth.BluetoothViewModel
import com.example.mobileapp.ui.route.PoiListSheet
import com.example.mobileapp.ui.route.RouteProgress
import com.example.mobileapp.ui.route.RouteProgressSheet
import com.example.mobileapp.ui.route.RouteSettings
import com.example.mobileapp.ui.route.RouteSettingsSheet
import com.example.mobileapp.ui.route.RouteStopsSheet
import com.example.mobileapp.ui.route.RouteViewModel
import com.example.mobileapp.ui.route.progress
import com.example.mobileapp.ui.route.roadReadyIndices
import com.example.mobileapp.ui.route.roadRouteAt
import com.example.mobileapp.ui.route.routeHeadline
import com.example.mobileapp.ui.route.routeChoiceLabel
import com.example.mobileapp.ui.route.routeSummary
import com.example.mobileapp.ui.settings.DebugMode
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.maplibre.android.geometry.LatLng

class MainActivity : AppCompatActivity() {

    private lateinit var mapView: AppMapView
    private val bluetoothViewModel: BluetoothViewModel by viewModels()
    /** Last route preferences; pre-fills the route settings sheet. */
    private var routeSettings = RouteSettings()
    private val routeViewModel: RouteViewModel by viewModels()
    private var locationJob: Job? = null

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                      permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true

        if (granted) {
            mapView.enableUserLocation()
            mapView.followUser()
        } else {
            Toast.makeText(this, R.string.location_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val bluetoothPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            openBluetoothDevices()
        } else {
            Toast.makeText(this, R.string.bluetooth_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (BluetoothAccess.isEnabled(this)) {
            openBluetoothDevices()
        } else {
            Toast.makeText(this, R.string.bluetooth_disabled, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        DebugMode.load(this)

        val statusBar = findViewById<MaterialCardView>(R.id.bluetoothStatusBar)
        val createRouteButton = findViewById<ExtendedFloatingActionButton>(R.id.createRouteButton)
        val centerButton = findViewById<FloatingActionButton>(R.id.centerButton)
        val poiListButton = findViewById<FloatingActionButton>(R.id.poiListButton)

        applyWindowInsets(statusBar, findViewById(R.id.bottomActions), listOf(centerButton, poiListButton))
        mapView = findViewById(R.id.mapView)
        mapView.attach(this, savedInstanceState)
        startUserLocation()

        statusBar.setOnClickListener { openBluetoothDevices() }
        observeBluetoothStatus()

        centerButton.setOnClickListener {
            if (mapView.enableUserLocation()) {
                mapView.followUser()
            } else {
                requestPermissionLauncher.launch(LocationProvider.REQUIRED_PERMISSIONS)
            }
        }
        routeSettings = RouteSettings.fromBundle(savedInstanceState?.getBundle(KEY_ROUTE_SETTINGS))
        createRouteButton.setOnClickListener { openRouteSettings() }
        supportFragmentManager.setFragmentResultListener(RouteSettingsSheet.REQUEST_KEY, this) { _, result ->
            routeSettings = RouteSettings.fromBundle(result)
            generateRoute(routeSettings)
        }
        poiListButton.setOnClickListener { showPoiList() }
        val routeInfoCard = findViewById<View>(R.id.routeInfoCard)
        routeInfoCard.setOnClickListener { showPoiList() }
        val sendButton = findViewById<View>(R.id.sendToDeviceButton)
        sendButton.setOnClickListener { sendRouteToDevice() }
        observeSending(sendButton)
        observeRoutes(
            RouteViews(
                poiListButton = poiListButton,
                sendButton = sendButton,
                infoCard = routeInfoCard,
                infoText = findViewById(R.id.routeInfoText),
                choiceScroll = findViewById(R.id.routeChoiceScroll),
                choiceGroup = findViewById(R.id.routeChoiceGroup),
                roadSwitch = findViewById(R.id.routeRoadSwitch),
            )
        )
        if (BuildConfig.DEBUG) enableDebugLocationOverride()
    }

    /**
     * Debug builds only: long-pressing the map lets you pretend you are at that point (for the map
     * marker and route/POI search) or return to the real GPS position.
     */
    private fun enableDebugLocationOverride() {
        mapView.getMapAsync { map ->
            map.addOnMapLongClickListener { point ->
                val locationProvider = mapView.locationProvider
                val options = buildList {
                    add(getString(R.string.debug_location_set_here))
                    if (locationProvider.isLocationOverridden) add(getString(R.string.debug_location_use_real))
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.debug_location_title)
                    .setItems(options.toTypedArray()) { _, which ->
                        if (which == 0) {
                            locationProvider.setLocationOverride(point.latitude, point.longitude)
                        } else {
                            locationProvider.clearLocationOverride()
                        }
                        // The marker moves via the location flow; bring the camera along.
                        if (mapView.enableUserLocation()) mapView.followUser()
                    }
                    .show()
                true
            }
        }
    }

    /**
     * Opens the list sheet, unless it's already showing: in debug mode the POI search details and
     * every found POI ([PoiListSheet]), otherwise the chosen route's stops ([RouteStopsSheet]).
     */
    private fun showPoiList() {
        val debug = DebugMode.enabled.value
        val tag = if (debug) PoiListSheet.TAG else RouteStopsSheet.TAG
        if (supportFragmentManager.findFragmentByTag(tag) != null) return
        (if (debug) PoiListSheet() else RouteStopsSheet()).show(supportFragmentManager, tag)
    }

    /** Views that show the route generation result. */
    private class RouteViews(
        val poiListButton: View,
        val sendButton: View,
        val infoCard: View,
        val infoText: TextView,
        val choiceScroll: View,
        val choiceGroup: ChipGroup,
        val roadSwitch: MaterialSwitch,
    )

    /** Search result whose pins the camera was last fitted to (debug mode). */
    private var fittedResult: PoiSearchResult? = null
    /** Routes the camera was last fitted to (normal mode). */
    private var fittedRoutes: List<PlannedRoute>? = null
    /** What the route chips currently show: routes and the indices of those with a chip. */
    private var chipsShown: Pair<List<PlannedRoute>, List<Int>>? = null

    /** Renders route generation on the map and the overlays, in debug or normal mode. */
    private fun observeRoutes(views: RouteViews) {
        views.roadSwitch.setOnCheckedChangeListener { _, checked -> routeViewModel.setShowRoad(checked) }
        views.choiceGroup.setOnCheckedStateChangeListener { group, checkedIds ->
            val index = checkedIds.firstOrNull()?.let { group.findViewById<View>(it)?.tag as? Int }
                ?: return@setOnCheckedStateChangeListener
            routeViewModel.selectRoute(index)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(routeViewModel.poiSearch, DebugMode.enabled, ::Pair).collect { (state, debug) ->
                    if (debug) renderDebug(state, views) else renderNormal(state, views)
                }
            }
        }
    }

    /**
     * Debug mode, everything as during development: every found POI is pinned (AI picks and the
     * route's stops highlighted), the route card shows full details with a switch between straight
     * lines and real roads, and the list button opens the POI search details.
     */
    private fun renderDebug(state: RouteViewModel.PoiSearchState, views: RouteViews) {
        views.poiListButton.isVisible = state != RouteViewModel.PoiSearchState.Idle
        val done = state as? RouteViewModel.PoiSearchState.Done
        val route = done?.route
        views.infoCard.isVisible = route != null
        views.sendButton.isVisible = route != null
        views.roadSwitch.isVisible = true
        if (done != null && route != null) {
            views.infoText.text = routeSummary(route, done.roadRoute, done.showRoad)
            if (views.roadSwitch.isChecked != done.showRoad) views.roadSwitch.isChecked = done.showRoad
        }
        showRouteChoices(views, done, done?.routes?.indices?.toList().orEmpty()) { position, index ->
            routeChoiceLabel(position, done!!.routes[index], done.roadRoutes.getOrNull(index), done.showRoad)
        }

        // Road shapes when asked for and available, otherwise straight lines.
        val useRoad = done != null && done.showRoad && done.roadRouteAt(done.selectedRoute) != null
        val lines = done?.routes.orEmpty().mapIndexed { index, planned ->
            done?.roadRouteAt(index)?.takeIf { useRoad }?.let(::roadPoints) ?: loopPoints(planned)
        }
        mapView.showRoute(
            lines.getOrNull(done?.selectedRoute ?: 0).orEmpty(),
            alternatives = lines.filterIndexed { index, _ -> index != done?.selectedRoute },
            dashed = !useRoad,
        )

        when (state) {
            is RouteViewModel.PoiSearchState.Done -> {
                // Fit the camera only for a fresh result, not when re-collecting it.
                val isNew = state.result !== fittedResult
                fittedResult = state.result
                // AI picks, plus the route's stops (which differ when the AI step failed).
                val picked = (state.selection as? RouteViewModel.PoiSelectionState.Selected)
                    ?.selection?.pois.orEmpty().mapTo(HashSet()) { it.id }
                route?.stops?.mapTo(picked) { it.id }
                mapView.showPins(
                    state.result.pois.map {
                        MapPin(
                            LatLng(it.latitude, it.longitude),
                            style = if (it.id in picked) MapPin.Style.HIGHLIGHTED else MapPin.Style.PLAIN,
                            title = it.name,
                        )
                    },
                    fitCamera = isNew,
                )
            }
            is RouteViewModel.PoiSearchState.Searching,
            RouteViewModel.PoiSearchState.Idle -> {
                fittedResult = null
                mapView.showPins(emptyList())
            }
            is RouteViewModel.PoiSearchState.Failed -> Unit
        }
    }

    /**
     * Normal mode: nothing until a route along roads is ready, then only routes along roads (the
     * chosen one blue, the others grey), the chosen route's stops as numbered pins, other routes'
     * stops as small grey pins, and a short summary with the route choice.
     */
    private fun renderNormal(state: RouteViewModel.PoiSearchState, views: RouteViews) {
        val done = (state as? RouteViewModel.PoiSearchState.Done)?.takeIf { state.progress() == RouteProgress.Ready }
        val shown = done?.roadReadyIndices().orEmpty()
        if (done != null && done.selectedRoute !in shown) {
            // The chosen route couldn't be routed along roads; show the first one that could.
            routeViewModel.selectRoute(shown.first())
            return
        }
        val route = done?.route
        val road = done?.roadRouteAt(done.selectedRoute)
        val ready = route != null && road != null
        views.poiListButton.isVisible = ready
        views.sendButton.isVisible = ready
        views.infoCard.isVisible = ready
        views.roadSwitch.isVisible = false
        showRouteChoices(views, done, shown) { position, index ->
            routeChoiceLabel(position, done!!.routes[index], done.roadRoutes[index], showRoad = true)
        }
        if (done == null || route == null || road == null) {
            fittedRoutes = null
            mapView.showRoute(emptyList())
            mapView.showPins(emptyList())
            return
        }
        views.infoText.text = routeHeadline(route, road)

        val selectedLine = roadPoints(road)
        mapView.showRoute(
            selectedLine,
            alternatives = shown.filter { it != done.selectedRoute }.mapNotNull { done.roadRouteAt(it)?.let(::roadPoints) },
            dashed = false,
        )
        val selectedIds = route.stops.mapTo(HashSet()) { it.id }
        val otherStops = shown.filter { it != done.selectedRoute }
            .flatMap { done.routes[it].stops }
            .filter { it.id !in selectedIds }
            .distinctBy { it.id }
        val pins = otherStops.map {
            MapPin(LatLng(it.latitude, it.longitude), style = MapPin.Style.SECONDARY, title = it.name)
        } + route.stops.mapIndexed { index, poi ->
            MapPin(LatLng(poi.latitude, poi.longitude), style = MapPin.Style.HIGHLIGHTED, number = index + 1, title = poi.name)
        }
        mapView.showPins(pins)
        if (done.routes !== fittedRoutes) {
            fittedRoutes = done.routes
            mapView.fitCamera(selectedLine + pins.map { it.position })
        }
    }

    /**
     * One chip per route in [indices] (into [done]'s routes), shown when there is more than one;
     * checking a chip makes that route the current one. [label] gets the chip position and route index.
     */
    private fun showRouteChoices(
        views: RouteViews,
        done: RouteViewModel.PoiSearchState.Done?,
        indices: List<Int>,
        label: (position: Int, index: Int) -> String,
    ) {
        val group = views.choiceGroup
        views.choiceScroll.isVisible = indices.size > 1
        val content = done?.routes.orEmpty() to indices
        if (content != chipsShown) {
            chipsShown = content
            group.removeAllViews()
            indices.forEach { index ->
                group.addView(Chip(this).apply {
                    id = View.generateViewId()
                    tag = index
                    isCheckable = true
                    isCheckedIconVisible = false
                })
            }
        }
        indices.forEachIndexed { position, index -> (group.getChildAt(position) as Chip).text = label(position, index) }
        val selected = indices.indexOf(done?.selectedRoute ?: return).takeIf { it >= 0 } ?: return
        val chip = group.getChildAt(selected)
        if (group.checkedChipId != chip.id) group.check(chip.id)
    }

    /** start → stops → start, for drawing a route as a closed loop. */
    private fun loopPoints(route: PlannedRoute): List<LatLng> {
        val start = LatLng(route.startLatitude, route.startLongitude)
        return listOf(start) + route.stops.map { LatLng(it.latitude, it.longitude) } + start
    }

    private fun roadPoints(road: RoadRoute) = road.points.map { (lat, lon) -> LatLng(lat, lon) }

    private fun openRouteSettings() {
        if (supportFragmentManager.findFragmentByTag(RouteSettingsSheet.TAG) != null) return
        RouteSettingsSheet.newInstance(routeSettings).show(supportFragmentManager, RouteSettingsSheet.TAG)
    }

    /**
     * Generates routes around the user: POI search, AI pick, route planning and road routing run in
     * [RouteViewModel]. Debug mode opens the detailed POI list, normal mode a simple progress sheet.
     */
    private fun generateRoute(settings: RouteSettings) {
        val locationProvider = mapView.locationProvider
        if (!locationProvider.hasLocationPermission()) {
            requestPermissionLauncher.launch(LocationProvider.REQUIRED_PERMISSIONS)
            return
        }
        locationJob?.cancel()
        locationJob = lifecycleScope.launch {
            val location = locationProvider.currentLocation.value
                ?: locationProvider.getCurrentLocation()?.toUserLocation()
            if (location == null) {
                Toast.makeText(this@MainActivity, R.string.route_location_unavailable, Toast.LENGTH_LONG).show()
                return@launch
            }
            routeViewModel.searchPois(settings, location.latitude, location.longitude)
            if (DebugMode.enabled.value) {
                // Search progress and every found POI.
                showPoiList()
            } else if (supportFragmentManager.findFragmentByTag(RouteProgressSheet.TAG) == null) {
                RouteProgressSheet().show(supportFragmentManager, RouteProgressSheet.TAG)
            }
        }
    }

    /**
     * Sends the chosen route (its stops in order, vehicle and scenic-roads preference) to the
     * connected device. Without a connection, opens the device picker instead.
     */
    private fun sendRouteToDevice() {
        val done = routeViewModel.poiSearch.value as? RouteViewModel.PoiSearchState.Done
        val route = done?.route ?: return
        if (bluetoothViewModel.connectionState.value !is BluetoothConnectionManager.State.Connected) {
            Toast.makeText(this, R.string.send_connect_first, Toast.LENGTH_SHORT).show()
            openBluetoothDevices()
            return
        }
        bluetoothViewModel.send(RouteMessage.encode(route, done.settings))
    }

    /** Disables the send button while sending and reports each send's outcome. */
    private fun observeSending(sendButton: View) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { bluetoothViewModel.isSending.collect { sendButton.isEnabled = !it } }
                launch {
                    bluetoothViewModel.sendResults.collect { sent ->
                        Toast.makeText(
                            this@MainActivity,
                            if (sent) R.string.send_success else R.string.send_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        }
    }

    /**
     * Opens the device picker, first walking through whatever is missing:
     * Bluetooth permissions, then turning Bluetooth on.
     */
    private fun openBluetoothDevices() {
        when {
            !BluetoothAccess.isSupported(this) ->
                Toast.makeText(this, R.string.bluetooth_not_supported, Toast.LENGTH_SHORT).show()
            !BluetoothAccess.hasPermissions(this) ->
                bluetoothPermissionLauncher.launch(BluetoothAccess.REQUIRED_PERMISSIONS)
            !BluetoothAccess.isEnabled(this) ->
                enableBluetoothLauncher.launch(BluetoothAccess.enableIntent())
            supportFragmentManager.findFragmentByTag(BluetoothDevicesSheet.TAG) == null ->
                BluetoothDevicesSheet().show(supportFragmentManager, BluetoothDevicesSheet.TAG)
        }
    }

    /** Mirrors the connection state in the top bar: text and coloured status dot. */
    private fun observeBluetoothStatus() {
        val statusText = findViewById<TextView>(R.id.bluetoothStatusText)
        val statusDot = findViewById<View>(R.id.bluetoothStatusDot)
        val icon = findViewById<ImageView>(R.id.bluetoothIcon)
        val idleIconTint = icon.imageTintList

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                bluetoothViewModel.connectionState.collect { state ->
                    val (text, dotColor) = when (state) {
                        BluetoothConnectionManager.State.Disconnected ->
                            getString(R.string.bluetooth_status_disconnected) to
                                R.color.status_disconnected
                        is BluetoothConnectionManager.State.Connecting ->
                            getString(R.string.bluetooth_status_connecting, state.device.displayName) to
                                R.color.status_connecting
                        is BluetoothConnectionManager.State.Connected ->
                            getString(R.string.bluetooth_status_connected, state.device.displayName) to
                                R.color.status_connected
                        is BluetoothConnectionManager.State.Failed ->
                            getString(R.string.bluetooth_status_failed, state.device.displayName) to
                                R.color.status_disconnected
                    }
                    statusText.text = text
                    statusDot.backgroundTintList =
                        ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, dotColor))
                    icon.imageTintList = if (state is BluetoothConnectionManager.State.Connected) {
                        ColorStateList.valueOf(ContextCompat.getColor(this@MainActivity, dotColor))
                    } else {
                        idleIconTint
                    }
                }
            }
        }
    }

    /** Shows the live position right away if permitted, otherwise asks for location permission. */
    private fun startUserLocation() {
        if (!mapView.enableUserLocation()) {
            requestPermissionLauncher.launch(LocationProvider.REQUIRED_PERMISSIONS)
        }
    }

    /** The map stays edge-to-edge; only the overlay controls are moved away from the system bars. */
    private fun applyWindowInsets(
        topBar: MaterialCardView,
        bottomButton: View,
        cornerButtons: List<FloatingActionButton>,
    ) {
        val baseBottomMargin = (bottomButton.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val cornerBaseMargins = cornerButtons.map { button ->
            (button.layoutParams as ViewGroup.MarginLayoutParams).let { it.marginEnd to it.bottomMargin }
        }
        val topBarContent = findViewById<View>(R.id.bluetoothStatusContent)
        val contentPadding = Rect(
            topBarContent.paddingLeft, topBarContent.paddingTop,
            topBarContent.paddingRight, topBarContent.paddingBottom
        )

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            // The bar's background reaches the screen edges (including under the status bar);
            // only its content is padded away from the system bars.
            topBarContent.setPadding(
                contentPadding.left + bars.left,
                contentPadding.top + bars.top,
                contentPadding.right + bars.right,
                contentPadding.bottom
            )
            bottomButton.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                bottomMargin = baseBottomMargin + bars.bottom
            }
            cornerButtons.zip(cornerBaseMargins) { button, (baseEnd, baseBottom) ->
                button.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    marginEnd = baseEnd + bars.right
                    bottomMargin = baseBottom + bars.bottom
                }
            }
            insets
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
        outState.putBundle(KEY_ROUTE_SETTINGS, routeSettings.toBundle())
    }

    private companion object {
        const val KEY_ROUTE_SETTINGS = "routeSettings"
    }
}
