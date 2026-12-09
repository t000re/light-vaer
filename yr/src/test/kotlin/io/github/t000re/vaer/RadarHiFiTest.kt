package io.github.t000re.vaer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RadarHiFiTest {
    private val n = RadarMap.COLS * RadarMap.ROWS
    private fun flat(v: Float) = FloatArray(n) { v }

    @Test
    fun `minutes blend the 5-minute frames around them`() {
        val frames = listOf(flat(0f), flat(1f), null)
        assertEquals(0f, RadarHiFi.levelsAt(frames, 0)!![0])
        assertEquals(0.4f, RadarHiFi.levelsAt(frames, 2)!![0], 1e-6f)
        assertEquals(1f, RadarHiFi.levelsAt(frames, 5)!![0])
        // The next frame is missing: hold the one before.
        assertEquals(1f, RadarHiFi.levelsAt(frames, 7)!![0])
        assertNull(RadarHiFi.levelsAt(listOf(null, null), 3))
        // A missing frame before: show the next one between them, nothing on the step itself.
        assertEquals(1f, RadarHiFi.levelsAt(listOf(null, flat(1f)), 3)!![0])
        assertNull(RadarHiFi.levelsAt(listOf(null, flat(1f)), 0))
    }

    @Test
    fun `dot area follows the level, solid at full, empty when dry`() {
        val pixels = IntArray(RadarHiFi.WIDTH * RadarHiFi.HEIGHT)
        fun coverage(level: Float): Double {
            RadarHiFi.render(flat(level), pixels, 0xFFFFFF)
            return pixels.sumOf { (it ushr 24).toDouble() } / 255.0 / pixels.size
        }
        assertEquals(0.0, coverage(0f))
        assertEquals(0.0, coverage(0.01f)) // below the floor: no shimmer on dry land
        assertEquals(1.0, coverage(1f), 1e-9)
        // Area is level^1.6.
        assertEquals(Math.pow(0.25, 1.6), coverage(0.25f), 0.01)
        assertEquals(Math.pow(0.5, 1.6), coverage(0.5f), 0.01)
        // Colour stays the rain colour; only alpha varies.
        RadarHiFi.render(flat(0.5f), pixels, 0x123456)
        assertTrue(pixels.filter { it != 0 }.all { it and 0xFFFFFF == 0x123456 })
    }

}

class RadarLoFiTest {
    @Test
    fun `lo-fi draws the map's Bayer dots into the bitmap`() {
        val levels = FloatArray(RadarMap.COLS * RadarMap.ROWS) { if (it % RadarMap.COLS < 90) 1f else 0f }
        val pixels = IntArray(RadarHiFi.WIDTH * RadarHiFi.HEIGHT)
        RadarLoFi.render(levels, pixels, 0xFFFFFF)
        val mask = RadarLoFi.mask(levels)
        // Heavy rain on the left half fills every cell; the right half is dry.
        assertEquals(90 * RadarMap.ROWS, mask.count)
        // A 4 px dot in the top-left of each cell, the 2 px gap empty.
        assertEquals(-1, pixels[0])
        assertEquals(-1, pixels[3 * RadarHiFi.WIDTH + 3])
        assertEquals(0, pixels[4])
        assertEquals(0, pixels[4 * RadarHiFi.WIDTH])
        assertEquals(0, pixels[RadarHiFi.WIDTH / 2 + 12])
        // Between two frames the minute blend gives in-between classes, not a hard cut.
        val light = FloatArray(levels.size) { RadarMap.level(0.5f) }
        val heavy = FloatArray(levels.size) { RadarMap.level(8f) }
        val counts = (0..5).map { m -> RadarLoFi.mask(RadarHiFi.levelsAt(listOf(light, heavy), m)!!).count }
        assertTrue(counts.zipWithNext().all { (a, b) -> b >= a } && counts.last() > counts.first(), "$counts")
    }
}
