package org.tucsoncommunity.kokoho.data

/**
 * In-memory metadata for a device address heard during a scan session.
 */
data class KnownDeviceEntity(
    val mac: String,
    val firstSeen: Long,
    val lastSeen: Long,
    /** Number of separate scanning sessions the device was heard in. */
    val sessions: Int,
    /** Throttled sighting count. */
    val detectCount: Int,
    val name: String? = null,
    val vendor: String? = null,
    val deviceType: String? = null,
    val favorite: Boolean = false,
    /** Your own note about it, from its device page. */
    val note: String? = null,
    /** Your own name for it, from its device page: shown in place of the name it broadcasts. */
    val alias: String? = null
)
