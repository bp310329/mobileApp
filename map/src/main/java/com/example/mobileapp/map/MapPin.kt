package com.example.mobileapp.map

import org.maplibre.android.geometry.LatLng

/**
 * A pin shown by [AppMapView.showPins].
 *
 * @property style how prominent the pin is; see [Style].
 * @property number shown inside a [Style.HIGHLIGHTED] pin instead of its star (e.g. stop order).
 * @property title shown next to the pin when it's tapped; tapping does nothing when `null`.
 */
data class MapPin(
    val position: LatLng,
    val style: Style = Style.PLAIN,
    val number: Int? = null,
    val title: String? = null,
) {
    enum class Style {
        /** Red pin. */
        PLAIN,
        /** Larger gold pin with a star (or [number]), drawn above the others. */
        HIGHLIGHTED,
        /** Small grey pin, drawn below the others. */
        SECONDARY,
    }
}
