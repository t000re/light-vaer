package io.github.t000re.vaer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DitherTest {
    @Test
    fun `bayer thresholds cover 64 distinct levels`() {
        val all = (0 until 8).flatMap { r -> (0 until 8).map { c -> Dither.threshold(c, r) } }.toSet()
        assertEquals(64, all.size)
        assertTrue(all.all { it > 0f && it < 1f })
        // The classic 8×8 matrix: first row 0 32 8 40 2 34 10 42.
        assertEquals(listOf(0, 32, 8, 40, 2, 34, 10, 42), (0 until 8).map { Math.round(Dither.threshold(it, 0) * 64 - 0.5f) })
    }

    @Test
    fun `density maps to the share of dots`() {
        for (d in listOf(0.25f, 0.5f, 0.75f)) {
            val mask = Dither.mask(40, 40) { _, _ -> d }
            assertEquals(d, mask.count / 1600f, 0.01f)
        }
        assertEquals(0, Dither.mask(8, 8) { _, _ -> 0f }.count)
        assertEquals(64, Dither.mask(8, 8) { _, _ -> 1f }.count)
    }

    @Test
    fun `shifted matrices give different dots at the same density`() {
        val masks = Dither.RADAR_FRAMES.map { (ox, oy) -> Dither.mask(4, 4, ox, oy, size = 4) { _, _ -> 0.3f } }
        assertEquals(4, masks.map { m -> (0 until 16).map { m[it % 4, it / 4] } }.toSet().size)
    }

    @Test
    fun `nowcast chart is empty when dry and fills to the baseline when wet`() {
        assertEquals(0, NowcastGeometry.mask(List(19) { 0f }).count)
        val full = NowcastGeometry.mask(List(19) { 1f })
        // Bottom row has the densest dither, top row the sparsest.
        val bottom = (0 until NowcastGeometry.COLS).count { full[it, NowcastGeometry.ROWS - 1] }
        val top = (0 until NowcastGeometry.COLS).count { full[it, 0] }
        assertTrue(bottom > top, "bottom $bottom, top $top")
    }

    @Test
    fun `chart curve never leaves 0 to 1`() {
        val levels = listOf(0f, 1f, 0f, 0f, 1f, 1f, 0f)
        for (k in 0..100) {
            val v = NowcastGeometry.levelAt(levels, k / 100f)
            assertTrue(v in 0f..1f)
        }
        // Between two zero points the curve stays on the baseline.
        assertEquals(0f, NowcastGeometry.levelAt(levels, 2.5f / 6f))
    }

    @Test
    fun `every illustration draws something inside its box`() {
        Illustration.entries.forEach { kind ->
            val mask = IllustrationArt.mask(kind)
            assertTrue(mask.count > 40, "$kind has ${mask.count} dots")
        }
    }

    @Test
    fun `bayer 4x4 follows the spec's thresholds`() {
        // Draw where intensity > B/16 + 1/32; first row of the 4×4 matrix is 0 8 2 10.
        assertEquals(listOf(0, 8, 2, 10), (0 until 4).map { Math.round((Dither.threshold(it, 0, size = 4) - 1f / 32) * 16) })
        // The five rain densities give 2, 5, 8, 12 and 16 dots of 16.
        val counts = listOf(0.15f, 0.3f, 0.5f, 0.75f, 1f).map { d -> Dither.mask(4, 4, size = 4) { _, _ -> d }.count }
        assertEquals(listOf(2, 5, 8, 12, 16), counts)
    }

    @Test
    fun `dilate spreads each dot to its eight neighbours, clipped at the edge`() {
        val mask = DotMask(10, 10).apply { this[5, 5] = true; this[0, 0] = true }
        val wide = mask.dilate()
        assertEquals(9 + 4, wide.count)
        assertTrue(wide[4, 4] && wide[6, 6] && wide[1, 1])
        assertEquals(2, mask.count) // the original is unchanged
    }

    @Test
    fun `illustration frames loop and change only a little`() {
        for (kind in Illustration.entries) {
            val frames = List(IllustrationArt.FRAMES) { IllustrationArt.mask(kind, it) }
            // The loop wraps: frame FRAMES is frame 0 again.
            assertEquals(frames[0].count, IllustrationArt.mask(kind, IllustrationArt.FRAMES).count)
            // Neighbouring frames differ, but by a small share of the dots.
            for (i in frames.indices) {
                val a = frames[i]
                val b = frames[(i + 1) % frames.size]
                var changed = 0
                for (row in 0 until a.rows) for (col in 0 until a.cols) if (a[col, row] != b[col, row]) changed++
                assertTrue(changed > 0, "$kind frame $i doesn't move")
                assertTrue(changed < a.count * 0.25, "$kind frame $i changes $changed of ${a.count}")
            }
        }
    }
}
