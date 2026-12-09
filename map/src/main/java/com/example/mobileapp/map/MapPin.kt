package com.example.mobileapp.map

import org.maplibre.android.geometry.LatLng

/**
 * A pin shown by [AppMapView.showPins].
 *
 * @property highlighted drawn as a larger gold pin with a star, above the plain pins.
 */
data class MapPin(val position: LatLng, val highlighted: Boolean = false)
