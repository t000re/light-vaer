package io.github.t000re.vaer

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PointNowcastTest {
    private val time = Instant.parse("2026-12-09T10:00:00Z")

    /** 1 km pixels around (50, 10), dry except a 10 mm/h band at lon 9.4–9.6 (about 30–40 km west). */
    private fun field(): LatLonField {
        val bounds = GeoBounds(49.0, 51.0, 8.0, 12.0)
        val w = 286; val h = 222
        val values = FloatArray(w * h) { k ->
            val lon = bounds.lonMin + (k % w + 0.5) / w * (bounds.lonMax - bounds.lonMin)
            if (lon in 9.4..9.6) 10f else 0f
        }
        return LatLonField(time, bounds, w, h, values)
    }

    @Test
    fun `a band moving east reaches the place later`() {
        // 0.2° of longitude per 30 minutes.
        val motion = Motion(0.0, 0.2 / 1800)
        val rates = PointNowcast.rates(field(), motion, 50.0, 10.0, time.epochSecond, 19)
        assertEquals(0.0, rates[0], 1e-9) // dry now
        // The band's middle is 0.5° west: it arrives after 75 minutes (k = 15).
        val wettest = rates.indices.maxByOrNull { rates[it] }!!
        assertTrue(wettest in 13..17, "wettest at $wettest: $rates")
        assertTrue(rates[wettest] > 5.0)
    }

    @Test
    fun `still air keeps it dry, and unseen spots count as dry`() {
        assertTrue(PointNowcast.rates(field(), Motion.STILL, 50.0, 10.0, time.epochSecond, 19).all { it == 0.0 })
        val blind = LatLonField(time, GeoBounds(49.0, 51.0, 8.0, 12.0), 4, 4, FloatArray(16) { Float.NaN })
        assertTrue(PointNowcast.rates(blind, Motion.STILL, 50.0, 10.0, time.epochSecond, 3).all { it == 0.0 })
    }

    @Test
    fun `OPERA in Europe, NEXRAD in the US, nothing elsewhere`() {
        val o = ObservedNowcast()
        assertEquals(NowcastSource.OPERA, o.sourceFor(52.52, 13.40)) // Berlin
        assertEquals(NowcastSource.OPERA, o.sourceFor(40.42, -3.70)) // Madrid
        assertEquals(NowcastSource.NEXRAD, o.sourceFor(41.88, -87.63)) // Chicago
        assertNull(o.sourceFor(35.68, 139.69)) // Tokyo
        assertNull(o.sourceFor(-33.87, 151.21)) // Sydney
    }
}
