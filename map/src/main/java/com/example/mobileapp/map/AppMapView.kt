package com.example.mobileapp.map

import android.annotation.SuppressLint
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.location.Location
import android.net.Uri
import android.os.Bundle
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.Insets
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.text.HtmlCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponent
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.roundToInt

/**
 * Self-contained map component: initialises MapLibre, hosts the [MapView], applies the style and
 * initial camera, forwards the host lifecycle to the map and shows the user's live position.
 *
 * Usage from the host activity/fragment:
 * ```
 * appMapView.attach(this, savedInstanceState)
 * // once location permission is granted:
 * appMapView.enableUserLocation()
 * // ...and in onSaveInstanceState:
 * appMapView.onSaveInstanceState(outState)
 * ```
 */
class AppMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr), DefaultLifecycleObserver {

    private val mapView: MapView

    /** Device location source; also usable by the host, e.g. via [LocationProvider.currentLocation]. */
    val locationProvider = LocationProvider(context)

    private var owner: LifecycleOwner? = null
    private var map: MapLibreMap? = null
    private var style: Style? = null

    /** Collects location updates while the host is at least STARTED; non-null once enabled. */
    private var trackingJob: Job? = null
    private var hasCenteredOnUser = false
    /** Latest fix, kept so a position that arrives before the style loads isn't lost. */
    private var lastLocation: Location? = null
    /** Pins currently requested by the host; re-applied when the style (re)loads. */
    private var pins: List<MapPin> = emptyList()
    /** Pin whose title is shown next to it (after a tap), if any. */
    private var labeledPin: MapPin? = null
    /** Route lines requested by the host; re-applied when the style (re)loads. */
    private var route: List<LatLng> = emptyList()
    private var alternativeRoutes: List<List<LatLng>> = emptyList()
    private var routeDashed = true

    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onTrimMemory(level: Int) {
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) mapView.onLowMemory()
        }

        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = mapView.onLowMemory()
    }

    /** Maptoolkit logo (required attribution), bottom-left; opens maptoolkit.org when tapped. */
    private val logoView: ImageView
    /** Maptoolkit / OpenStreetMap copyright line (required attribution), bottom-right. */
    private val copyrightView: TextView
    /** Latest system-bar insets, used to keep MapLibre's attribution button clear of them. */
    private var attributionInsets = Insets.NONE

    init {
        // MapLibre must be initialised before a MapView is created.
        MapLibre.getInstance(context.applicationContext)
        mapView = MapView(context)
        addView(mapView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        logoView = createLogoView()
        copyrightView = createCopyrightView()
        addView(logoView)
        addView(copyrightView)
        applyAttributionInsets()
    }

    /**
     * Maptoolkit requires its logo (min. 24dp high, linking to maptoolkit.org) and the copyright
     * line to stay visible on every map: https://docs.maptoolkit.org/attribution/
     */
    private fun createLogoView() = ImageView(context).apply {
        setImageResource(R.drawable.maptoolkit_logo)
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_START
        contentDescription = context.getString(R.string.maptoolkit_logo_description)
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, dp(LOGO_HEIGHT_DP), Gravity.BOTTOM or Gravity.START)
        setOnClickListener {
            val url = context.getString(R.string.maptoolkit_logo_url)
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                .onFailure { Log.w(TAG, "No app can open $url", it) }
        }
    }

    private fun createCopyrightView() = TextView(context).apply {
        text = HtmlCompat.fromHtml(
            context.getString(R.string.map_copyright_html),
            HtmlCompat.FROM_HTML_MODE_COMPACT,
        )
        movementMethod = LinkMovementMethod.getInstance()
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(COPYRIGHT_TEXT_COLOR)
        setLinkTextColor(COPYRIGHT_TEXT_COLOR)
        setBackgroundColor(COPYRIGHT_BACKGROUND_COLOR)
        setPadding(dp(4), dp(1), dp(4), dp(1))
        layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
    }

    /** Keeps the attribution clear of the system bars, since the map is drawn edge-to-edge. */
    private fun applyAttributionInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            logoView.updateLayoutParams<LayoutParams> {
                leftMargin = dp(LOGO_MARGIN_DP) + bars.left
                bottomMargin = dp(LOGO_MARGIN_DP) + bars.bottom
            }
            copyrightView.updateLayoutParams<LayoutParams> {
                rightMargin = bars.right
                bottomMargin = bars.bottom
            }
            attributionInsets = bars
            map?.let(::positionAttributionButton)
            insets
        }
    }

    /**
     * MapLibre's own "i" attribution button (also shows the Maptoolkit/OSM credits from the style)
     * must stay enabled; it is placed right of the Maptoolkit logo. MapLibre's logo is hidden so it
     * does not compete with the Maptoolkit one in the same corner.
     */
    private fun positionAttributionButton(map: MapLibreMap) {
        val logoWidth = dp(LOGO_HEIGHT_DP) * LOGO_ASPECT_RATIO
        map.uiSettings.apply {
            isLogoEnabled = false
            isAttributionEnabled = true
            attributionGravity = Gravity.BOTTOM or Gravity.START
            setAttributionMargins(
                attributionInsets.left + dp(LOGO_MARGIN_DP * 2) + logoWidth.toInt(),
                0,
                0,
                attributionInsets.bottom + dp(LOGO_MARGIN_DP),
            )
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    /** Binds the map to [owner]'s lifecycle. Call once, from the host's `onCreate`. */
    fun attach(owner: LifecycleOwner, savedInstanceState: Bundle?) {
        check(this.owner == null) { "AppMapView is already attached" }
        this.owner = owner

        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync(::configureMap)
        context.applicationContext.registerComponentCallbacks(memoryCallbacks)
        owner.lifecycle.addObserver(this)
    }

    /** Must be forwarded from the host's `onSaveInstanceState`. */
    fun onSaveInstanceState(outState: Bundle) {
        mapView.onSaveInstanceState(outState)
    }

    /** Runs [callback] once the underlying map is ready. */
    fun getMapAsync(callback: (MapLibreMap) -> Unit) {
        mapView.getMapAsync(callback)
    }

    /**
     * Starts showing the user's real-time position (marker + camera follow).
     * The host must have obtained [LocationProvider.REQUIRED_PERMISSIONS] first.
     *
     * @return `false` when no location permission is granted.
     */
    fun enableUserLocation(): Boolean {
        if (!locationProvider.hasLocationPermission()) return false
        val owner = checkNotNull(owner) { "Call attach() before enableUserLocation()" }
        if (trackingJob != null) return true

        style?.let(::activateLocationComponent)
        // Updates run only while the host is visible and stop automatically in onStop.
        trackingJob = owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                locationProvider.locationUpdates()
                    .catch { e -> Log.w(TAG, "Location updates failed", e) }
                    .collect { location -> onLocationUpdate(location) }
            }
        }
        return true
    }

    /** Re-centers the camera on the user and resumes following them. */
    fun followUser() {
        val component = activeLocationComponent() ?: return
        component.setCameraMode(
            CameraMode.TRACKING,
            MapConfig.CAMERA_TRANSITION_MS,
            MapConfig.USER_LOCATION_ZOOM,
            null,
            null,
            null,
        )
    }

    /**
     * Shows a pin for each of [pins] (see [MapPin.Style]), replacing previously shown pins.
     * Tapping a pin with a title shows the title next to it; tapping elsewhere hides it.
     * An empty list removes all pins. Safe to call before the map/style has loaded.
     *
     * @param fitCamera when `true` (and there are pins), stops following the user and moves the
     *   camera so that all pins and the user's position are visible. [followUser] resumes following.
     */
    fun showPins(pins: List<MapPin>, fitCamera: Boolean = false) {
        this.pins = pins
        // Keep the open label while its pin is still shown (e.g. on unrelated updates).
        labeledPin = labeledPin?.let { open -> pins.firstOrNull { it.position == open.position && it.title == open.title } }
        style?.let(::applyPins)
        if (fitCamera && pins.isNotEmpty()) fitCamera(pins.map { it.position })
    }

    private fun applyPins(style: Style) {
        addImageIfMissing(style, PIN_IMAGE_ID, R.drawable.map_pin)
        addImageIfMissing(style, PIN_HIGHLIGHTED_IMAGE_ID, R.drawable.map_pin_highlighted)
        addImageIfMissing(style, PIN_SECONDARY_IMAGE_ID, R.drawable.map_pin_secondary)
        val features = FeatureCollection.fromFeatures(
            pins.mapIndexed { index, pin ->
                Feature.fromGeometry(Point.fromLngLat(pin.position.longitude, pin.position.latitude)).apply {
                    addStringProperty(PIN_ICON_PROPERTY, pinImage(style, pin))
                    // Higher keys are drawn on top: highlighted over plain over secondary.
                    addNumberProperty(PIN_SORT_PROPERTY, pin.style.ordinal.let { if (pin.style == MapPin.Style.SECONDARY) -1 else it })
                    addNumberProperty(PIN_INDEX_PROPERTY, index)
                }
            }
        )
        val source = style.getSourceAs<GeoJsonSource>(PIN_SOURCE_ID)
        if (source != null) {
            source.setGeoJson(features)
        } else {
            style.addSource(GeoJsonSource(PIN_SOURCE_ID, features))
            style.addLayer(
                SymbolLayer(PIN_LAYER_ID, PIN_SOURCE_ID).withProperties(
                    PropertyFactory.iconImage(Expression.get(PIN_ICON_PROPERTY)),
                    PropertyFactory.symbolSortKey(Expression.get(PIN_SORT_PROPERTY)),
                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                )
            )
        }
        applyPinLabel(style)
    }

    /** Image id for [pin], creating numbered pin images on first use. */
    private fun pinImage(style: Style, pin: MapPin): String = when (pin.style) {
        MapPin.Style.PLAIN -> PIN_IMAGE_ID
        MapPin.Style.SECONDARY -> PIN_SECONDARY_IMAGE_ID
        MapPin.Style.HIGHLIGHTED -> {
            val number = pin.number
            if (number == null) {
                PIN_HIGHLIGHTED_IMAGE_ID
            } else {
                val id = "$PIN_NUMBER_IMAGE_PREFIX$number"
                if (style.getImage(id) == null) style.addImage(id, numberedPinBitmap(number))
                id
            }
        }
    }

    /** The gold pin with [number] in white in its head (the head's centre is at 13/36 of the height). */
    private fun numberedPinBitmap(number: Int): Bitmap {
        val bitmap = checkNotNull(ContextCompat.getDrawable(context, R.drawable.map_pin_numbered)).toBitmap()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            textSize = dp(if (number < 10) 15 else 13).toFloat()
        }
        val centerY = bitmap.height * 13f / 36f - (paint.descent() + paint.ascent()) / 2
        Canvas(bitmap).drawText(number.toString(), bitmap.width / 2f, centerY, paint)
        return bitmap
    }

    /** Shows the title of the pin at [point] next to it, or hides the open one; `true` if a pin was hit. */
    private fun onMapClick(map: MapLibreMap, point: LatLng): Boolean {
        val screen = map.projection.toScreenLocation(point)
        val radius = dp(PIN_TAP_RADIUS_DP).toFloat()
        val hit = map.queryRenderedFeatures(
            RectF(screen.x - radius, screen.y - radius, screen.x + radius, screen.y + radius), PIN_LAYER_ID,
        )
            .mapNotNull { feature -> feature.getNumberProperty(PIN_INDEX_PROPERTY)?.toInt()?.let(pins::getOrNull) }
            .filter { it.title != null }
            // Several pins under the finger: the most prominent one.
            .maxByOrNull { if (it.style == MapPin.Style.SECONDARY) -1 else it.style.ordinal }
        labeledPin = if (hit == labeledPin) null else hit
        style?.let(::applyPinLabel)
        return hit != null
    }

    private fun applyPinLabel(style: Style) {
        val pin = labeledPin
        val features = if (pin == null) {
            FeatureCollection.fromFeatures(emptyList())
        } else {
            style.removeImage(PIN_LABEL_IMAGE_ID)
            style.addImage(PIN_LABEL_IMAGE_ID, labelBitmap(pin.title.orEmpty()))
            FeatureCollection.fromFeature(Feature.fromGeometry(Point.fromLngLat(pin.position.longitude, pin.position.latitude)))
        }
        val source = style.getSourceAs<GeoJsonSource>(PIN_LABEL_SOURCE_ID)
        if (source == null) {
            style.addSource(GeoJsonSource(PIN_LABEL_SOURCE_ID, features))
            style.addLayer(
                SymbolLayer(PIN_LABEL_LAYER_ID, PIN_LABEL_SOURCE_ID).withProperties(
                    PropertyFactory.iconImage(PIN_LABEL_IMAGE_ID),
                    PropertyFactory.iconAnchor(Property.ICON_ANCHOR_LEFT),
                    PropertyFactory.iconAllowOverlap(true),
                    PropertyFactory.iconIgnorePlacement(true),
                )
            )
        } else {
            source.setGeoJson(features)
        }
        if (pin != null) {
            // Right of the pin's head: (half pin width + gap, head centre above the tip), in dp.
            val (width, headHeight) = when (pin.style) {
                MapPin.Style.HIGHLIGHTED -> 36f to 29.4f
                MapPin.Style.PLAIN -> 28f to 23f
                MapPin.Style.SECONDARY -> 20f to 16.6f
            }
            style.getLayer(PIN_LABEL_LAYER_ID)?.setProperties(
                PropertyFactory.iconOffset(arrayOf(width / 2 + 2f, -headHeight)),
            )
        }
    }

    /** Rounded white label with [text], like a map callout. */
    private fun labelBitmap(text: String): Bitmap {
        val metrics = resources.displayMetrics
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LABEL_TEXT_COLOR
            typeface = Typeface.DEFAULT_BOLD
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LABEL_TEXT_SP, metrics)
        }
        val shown = TextUtils.ellipsize(text, TextPaint(paint), dp(LABEL_MAX_WIDTH_DP).toFloat(), TextUtils.TruncateAt.END).toString()
        val padX = dp(8).toFloat()
        val padY = dp(5).toFloat()
        val border = dp(1).toFloat()
        val width = (paint.measureText(shown) + 2 * padX + 2 * border).toInt()
        val height = (paint.fontMetrics.let { it.descent - it.ascent } + 2 * padY + 2 * border).toInt()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { density = metrics.densityDpi }
        val canvas = Canvas(bitmap)
        val radius = dp(6).toFloat()
        val box = RectF(border / 2, border / 2, width - border / 2, height - border / 2)
        canvas.drawRoundRect(box, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        canvas.drawRoundRect(box, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LABEL_BORDER_COLOR
            style = Paint.Style.STROKE
            strokeWidth = border
        })
        canvas.drawText(shown, border + padX, border + padY - paint.fontMetrics.ascent, paint)
        return bitmap
    }

    /**
     * Draws a line through [points] in the given order (pass the start again at the end for a
     * closed loop), below the pins, replacing the previous line. [alternatives] (other routes the
     * user can switch to) are drawn thinner and grey, below the main line. Empty lists remove them.
     * [dashed] lines mark straight connections between stops; solid ones follow real roads.
     * Safe to call before the map/style has loaded.
     */
    fun showRoute(points: List<LatLng>, alternatives: List<List<LatLng>> = emptyList(), dashed: Boolean = true) {
        route = points
        alternativeRoutes = alternatives
        routeDashed = dashed
        style?.let(::applyRoute)
    }

    private fun applyRoute(style: Style) {
        val dashes = arrayOf(2f, 1.5f)
        // Added bottom-up below the pins: alternatives (solid, dashed), then main (solid, dashed).
        fun add(layer: LineLayer) =
            if (style.getLayer(PIN_LAYER_ID) != null) style.addLayerBelow(layer, PIN_LAYER_ID) else style.addLayer(layer)
        fun lineLayer(id: String, source: String, color: Int, width: Float, dashed: Boolean) =
            LineLayer(id, source).withProperties(
                PropertyFactory.lineColor(color),
                PropertyFactory.lineWidth(width),
                PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
                PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            ).apply { if (dashed) setProperties(PropertyFactory.lineDasharray(dashes)) }

        val none = emptyList<List<LatLng>>()
        setLines(style, ALTERNATIVE_ROAD_SOURCE_ID, if (routeDashed) none else alternativeRoutes) {
            add(lineLayer("$it-layer", it, ALTERNATIVE_ROUTE_COLOR, ALTERNATIVE_ROUTE_WIDTH_DP, dashed = false))
        }
        setLines(style, ALTERNATIVE_ROUTE_SOURCE_ID, if (routeDashed) alternativeRoutes else none) {
            add(lineLayer("$it-layer", it, ALTERNATIVE_ROUTE_COLOR, ALTERNATIVE_ROUTE_WIDTH_DP, dashed = true))
        }
        setLines(style, ROAD_SOURCE_ID, if (routeDashed) none else listOf(route)) {
            add(lineLayer("$it-layer", it, ROUTE_COLOR, ROUTE_WIDTH_DP, dashed = false))
        }
        setLines(style, ROUTE_SOURCE_ID, if (routeDashed) listOf(route) else none) {
            add(lineLayer("$it-layer", it, ROUTE_COLOR, ROUTE_WIDTH_DP, dashed = true))
        }
    }

    /** Puts [lines] into the GeoJSON source [sourceId], creating it and its layer ([addLayer]) on first use. */
    private fun setLines(style: Style, sourceId: String, lines: List<List<LatLng>>, addLayer: (String) -> Unit) {
        val features = FeatureCollection.fromFeatures(
            lines.filter { it.size >= 2 }.map { line ->
                Feature.fromGeometry(LineString.fromLngLats(line.map { Point.fromLngLat(it.longitude, it.latitude) }))
            }
        )
        val source = style.getSourceAs<GeoJsonSource>(sourceId)
        if (source != null) {
            source.setGeoJson(features)
            return
        }
        style.addSource(GeoJsonSource(sourceId, features))
        addLayer(sourceId)
    }

    private fun addImageIfMissing(style: Style, id: String, drawableRes: Int) {
        if (style.getImage(id) != null) return
        val drawable = checkNotNull(ContextCompat.getDrawable(context, drawableRes))
        style.addImage(id, drawable.toBitmap())
    }

    /**
     * Stops following the user and moves the camera so that [points] and the user's position are
     * visible. [followUser] resumes following.
     */
    fun fitCamera(points: List<LatLng>) {
        if (points.isEmpty()) return
        val map = map ?: return
        // Otherwise the next location fix would pull the camera back to the user.
        activeLocationComponent()?.cameraMode = CameraMode.NONE
        hasCenteredOnUser = true

        val all = points + listOfNotNull(lastLocation?.let { LatLng(it.latitude, it.longitude) })
        val update = if (all.size == 1) {
            CameraUpdateFactory.newLatLngZoom(all.first(), MapConfig.USER_LOCATION_ZOOM)
        } else {
            val padding = dp(PIN_FIT_PADDING_DP)
            CameraUpdateFactory.newLatLngBounds(
                LatLngBounds.Builder().includes(all).build(),
                attributionInsets.left + padding,
                attributionInsets.top + padding,
                attributionInsets.right + padding,
                attributionInsets.bottom + padding,
            )
        }
        map.animateCamera(update, MapConfig.CAMERA_TRANSITION_MS.toInt())
    }

    private fun configureMap(map: MapLibreMap) {
        this.map = map
        map.addOnMapClickListener { point -> onMapClick(map, point) }
        positionAttributionButton(map)
        map.cameraPosition = CameraPosition.Builder()
            .target(MapConfig.DEFAULT_CENTER)
            .zoom(MapConfig.DEFAULT_ZOOM)
            .build()
        map.setStyle(Style.Builder().fromUri(MapConfig.STYLE_URL)) { loadedStyle ->
            style = loadedStyle
            if (route.isNotEmpty() || alternativeRoutes.isNotEmpty()) applyRoute(loadedStyle)
            if (pins.isNotEmpty()) applyPins(loadedStyle)
            if (trackingJob != null) activateLocationComponent(loadedStyle)
        }
    }

    /**
     * Uses MapLibre's location component purely as the renderer (location puck + camera tracking).
     * Positions come from [LocationProvider] (fused provider) and are pushed in via
     * [LocationComponent.forceLocationUpdate], so MapLibre's own location engine stays disabled.
     */
    @SuppressLint("MissingPermission") // permission verified in enableUserLocation()
    private fun activateLocationComponent(style: Style) {
        val component = map?.locationComponent ?: return
        if (!component.isLocationComponentActivated) {
            component.activateLocationComponent(
                LocationComponentActivationOptions.builder(context, style)
                    .useDefaultLocationEngine(false)
                    .build()
            )
        }
        component.isLocationComponentEnabled = true
        component.renderMode = RenderMode.NORMAL
        lastLocation?.let(::onLocationUpdate)
    }

    private fun onLocationUpdate(location: Location) {
        lastLocation = location
        val component = activeLocationComponent() ?: return
        component.forceLocationUpdate(location)
        if (!hasCenteredOnUser) {
            hasCenteredOnUser = true
            followUser()
        }
    }

    private fun activeLocationComponent(): LocationComponent? =
        map?.locationComponent?.takeIf { it.isLocationComponentActivated }

    override fun onStart(owner: LifecycleOwner) = mapView.onStart()

    override fun onResume(owner: LifecycleOwner) = mapView.onResume()

    override fun onPause(owner: LifecycleOwner) = mapView.onPause()

    override fun onStop(owner: LifecycleOwner) = mapView.onStop()

    override fun onDestroy(owner: LifecycleOwner) {
        owner.lifecycle.removeObserver(this)
        context.applicationContext.unregisterComponentCallbacks(memoryCallbacks)
        trackingJob = null
        map = null
        style = null
        mapView.onDestroy()
    }

    private companion object {
        const val TAG = "AppMapView"

        /** Maptoolkit's minimum logo height on Android. */
        const val LOGO_HEIGHT_DP = 24
        const val LOGO_MARGIN_DP = 8
        /** Width / height of res/drawable-xxhdpi/maptoolkit_logo.png (227 x 72 px). */
        const val LOGO_ASPECT_RATIO = 227f / 72f

        const val COPYRIGHT_TEXT_COLOR = 0xFF333333.toInt()
        const val COPYRIGHT_BACKGROUND_COLOR = 0xB3FFFFFF.toInt()

        const val PIN_IMAGE_ID = "app-pin"
        const val PIN_HIGHLIGHTED_IMAGE_ID = "app-pin-highlighted"
        const val PIN_SECONDARY_IMAGE_ID = "app-pin-secondary"
        const val PIN_NUMBER_IMAGE_PREFIX = "app-pin-number-"
        const val PIN_ICON_PROPERTY = "icon"
        const val PIN_SORT_PROPERTY = "sort"
        const val PIN_INDEX_PROPERTY = "index"
        const val PIN_LABEL_IMAGE_ID = "app-pin-label"
        const val PIN_LABEL_SOURCE_ID = "app-pin-label"
        const val PIN_LABEL_LAYER_ID = "app-pin-label-layer"
        const val PIN_TAP_RADIUS_DP = 12
        const val LABEL_TEXT_SP = 13f
        const val LABEL_MAX_WIDTH_DP = 220
        const val LABEL_TEXT_COLOR = 0xFF212121.toInt()
        const val LABEL_BORDER_COLOR = 0x33000000
        const val PIN_SOURCE_ID = "app-pins"
        const val PIN_LAYER_ID = "app-pins-layer"
        const val ROUTE_SOURCE_ID = "app-route"
        const val ROAD_SOURCE_ID = "app-route-road"
        const val ROUTE_COLOR = 0xFF1565C0.toInt()
        const val ROUTE_WIDTH_DP = 4f
        const val ALTERNATIVE_ROUTE_SOURCE_ID = "app-route-alternatives"
        const val ALTERNATIVE_ROAD_SOURCE_ID = "app-route-alternatives-road"
        const val ALTERNATIVE_ROUTE_COLOR = 0xFF78909C.toInt()
        const val ALTERNATIVE_ROUTE_WIDTH_DP = 2.5f
        /** Margin around the pins when the camera is fitted to them; also clears the pin icon height. */
        const val PIN_FIT_PADDING_DP = 64
    }
}
