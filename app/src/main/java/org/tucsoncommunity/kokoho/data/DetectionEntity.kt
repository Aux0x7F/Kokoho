package org.tucsoncommunity.kokoho.data

/** One logged watchlist / signature match projected from Unified DB v2. */
data class DetectionEntity(
    val id: Long = 0,
    val mac: String,
    val label: String,
    val source: String, // "BLE" or "WIFI"
    val rssi: Int,
    val timestamp: Long,
    val latitude: Double? = null,
    val longitude: Double? = null,
    /** A detect.Category name. */
    val category: String = "CUSTOM",
    val confidence: Int = 0,
    val evidence: String = "",
    val vendor: String? = null,
    val deviceName: String? = null,
    /** The radio side in words ("5 GHz · channel 36 · WPA2"). */
    val radio: String? = null,
    /** Which radio heard it ("USB WiFi", "ESP32", "Bluetooth", "via Pixel 7"). */
    val heardBy: String? = null
)

/** Spatial bounding spot of a stationary router/printer hydrated into [org.tucsoncommunity.kokoho.detect.FixedRouter]. */
data class Spot(
    val mac: String,
    val lat: Double,
    val lon: Double,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double
)
