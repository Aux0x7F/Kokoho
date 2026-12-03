package org.tucsoncommunity.kokoho.online

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A police aircraft lookup returns the latest live position while the feed is fresh. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AircraftFocusTest {

    private fun plane(hex: String, lat: Double) =
        PoliceAircraft.Seen(PoliceAircraft.Plane(hex, "POL1", null, null, null, lat, -70.0, 1500, 90.0, 45.0, false), null)

    @After
    fun clear() { PoliceAircraft.latest = emptyList(); PoliceAircraft.latestAt = 0L }

    @Test
    fun theLatestPositionWhileTheFeedIsFresh() {
        PoliceAircraft.latest = listOf(plane("a1b2c3", 45.1), plane("ffffff", 46.0))
        PoliceAircraft.latestAt = 1_000_000L
        assertEquals(45.1, PoliceAircraft.current("A1B2C3", now = 1_000_000L + 60_000L)!!.plane.lat, 1e-9)
        assertNull("gone from the feed", PoliceAircraft.current("000001", now = 1_000_000L))
        assertNull("feed older than 3 minutes", PoliceAircraft.current("a1b2c3", now = 1_000_000L + 4 * 60_000L))
    }
}
