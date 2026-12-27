package nook.feature.location

import nook.core.location.GeoPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationDisplayTest {
    @Test
    fun freshnessReadsLikeAPerson() {
        assertEquals(Freshness.JustNow, LocationDisplay.freshness(-5))
        assertEquals(Freshness.JustNow, LocationDisplay.freshness(4_999))
        assertEquals(Freshness.Seconds(12), LocationDisplay.freshness(12_400))
        assertEquals(Freshness.Minutes(4), LocationDisplay.freshness(4 * 60_000L + 59_000))
        assertEquals(Freshness.Hours(2), LocationDisplay.freshness(2 * 3_600_000L))
    }

    @Test
    fun theRadarNeedsThisPhonesOwnPosition() {
        assertNull(LocationDisplay.radar(null, PARIS))
        val london = GeoPoint.of(51.5074, -0.1278)
        val fix = LocationDisplay.radar(PARIS, london)!!
        assertTrue(fix.distanceMeters in 340_000.0..345_000.0)
        assertEquals(7, LocationDisplay.compassPoint(fix.bearingDegrees)) // North-west.
        assertEquals(0, LocationDisplay.compassPoint(-10.0))
        assertEquals(0, LocationDisplay.compassPoint(359.0))
        assertEquals(2, LocationDisplay.compassPoint(90.0))
    }

    @Test
    fun theScaleAlwaysHoldsTheDotAndItsAccuracy() {
        listOf(0.0, 40.0, 499.0, 1_999.0, 12_345.0, 19_000_000.0).forEach { distance ->
            assertTrue(LocationDisplay.scaleMeters(distance, 30) >= distance)
        }
        assertEquals(false to "740", LocationDisplay.distanceParts(740.4))
        assertEquals(true to "250", LocationDisplay.distanceParts(250_400.0))
    }
}
