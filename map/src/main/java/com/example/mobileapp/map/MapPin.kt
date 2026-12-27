package com.example.mobileapp.map

import org.maplibre.android.geometry.LatLng

/**
 * A pin shown by [AppMapView.showPins].
 *
 * @property style how prominent the pin is; see [Style].
 * @property number shown inside a [Style.HIGHLIGHTED] pin (e.g. stop order); required for that style.
 * @property title shown next to the pin when it's tapped; tapping does nothing when `null`.
 */
data class MapPin(
    val position: LatLng,
    val style: Style,
    val number: Int? = null,
    val title: String? = null,
) {
    init {
        require(style != Style.HIGHLIGHTED || number != null) { "A highlighted pin needs a number" }
    }

    enum class Style {
        /** Larger gold pin with [number] in it, drawn above the others. */
        HIGHLIGHTED,
        /** Small grey pin, drawn below the others. */
        SECONDARY,
    }
}
