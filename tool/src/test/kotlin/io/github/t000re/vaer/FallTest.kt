package io.github.t000re.vaer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FallTest {
    @Test
    fun `one drop or flake per tenth of a millimetre`() {
        assertEquals(5, Fall.count(0.5))
        assertEquals(25, Fall.count(2.5))
        assertEquals(0, Fall.count(0.04))
        assertEquals(Fall.MAX, Fall.count(80.0))
    }

    @Test
    fun `drops are three dots and move`() {
        val rain = Fall.mask(count = 1, frame = 3, cols = 180, rows = 180)
        assertTrue(rain.count in 1..3) // fewer only at the edges
        val a = Fall.mask(25, 10, 180, 180)
        val b = Fall.mask(25, 11, 180, 180)
        var changed = 0
        for (r in 0 until 180) for (c in 0 until 180) if (a[c, r] != b[c, r]) changed++
        assertTrue(changed > 0)
        assertEquals(0, Fall.mask(0, 5, 180, 180).count)
    }

    /** How far flakes travel across and down, on average, over [frames] steps (unwrapped). */
    private fun drift(field: SnowField, frames: Int, windSpeed: Double, windFrom: Double?): Pair<Double, Double> {
        var dx = 0.0; var dy = 0.0; var n = 0
        repeat(frames) {
            val before = List(field.count) { field.position(it) }
            field.step(windSpeed, windFrom)
            for (i in 0 until field.count) {
                val (x0, y0) = before[i]
                val (x1, y1) = field.position(i)
                if (y1 < y0) continue // came back at the top
                var d = x1 - x0
                if (d > field.cols / 2) d -= field.cols
                if (d < -field.cols / 2) d += field.cols
                dx += d; dy += y1 - y0; n++
            }
        }
        return Pair(dx / n, dy / n)
    }

    @Test
    fun `snow sinks slowly, sways in calm air and blows sideways in wind`() {
        val calm = drift(SnowField(50, 180, 180), 300, 0.0, null)
        assertTrue(calm.second in 0.4..1.1, "sinks under a cell a frame: $calm")
        assertTrue(kotlin.math.abs(calm.first) < 0.1, "no drift without wind: $calm")
        // Sørreisa: 7 m/s from the south-east, blowing to the north-west (left on screen).
        val windy = drift(SnowField(50, 180, 180), 300, 7.0, 135.0)
        assertTrue(windy.first < -0.9, "left: $windy")
        assertTrue(-windy.first > 1.3 * windy.second, "more across than down: $windy")
        val westerly = drift(SnowField(50, 180, 180), 300, 10.0, 270.0)
        assertTrue(westerly.first > 2.0, "right: $westerly")
    }

    @Test
    fun `gusts are local and fast, and the snow is seeded`() {
        // 7 m/s westerly: the calm drift is about 1.9 cells a frame to the right.
        val field = SnowField(60, 180, 180)
        repeat(30) { field.step(7.0, 270.0) }
        var fastest = 0f
        var mostCaughtAtOnce = 0.0
        repeat(600) {
            field.step(7.0, 270.0)
            val speeds = List(60) { i -> field.velocity(i).let { (x, y) -> kotlin.math.hypot(x - 1.9f, y - 0.8f) } }
            fastest = maxOf(fastest, speeds.max())
            mostCaughtAtOnce = maxOf(mostCaughtAtOnce, speeds.count { it > 1f } / 60.0)
        }
        assertTrue(fastest > 2f, "some flakes get flung: $fastest")
        assertTrue(mostCaughtAtOnce < 0.5, "never most flakes at once: $mostCaughtAtOnce")
        assertTrue(mostCaughtAtOnce > 0.0)
        val a = SnowField(20, 180, 180).apply { repeat(50) { step(5.0, 270.0) } }
        val b = SnowField(20, 180, 180).apply { repeat(50) { step(5.0, 270.0) } }
        assertEquals(List(20) { a.position(it) }, List(20) { b.position(it) })
    }
}
