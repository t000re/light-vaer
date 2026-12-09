package io.github.t000re.vaer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WindTest {
    private fun ascii(m: DotMask) = (0 until m.rows).joinToString("\n") { r -> (0 until m.cols).joinToString("") { if (m[it, r]) "#" else "." } }

    /** Mean column and row of the arrow's dots, weighted to the far end: where it points. */
    private fun heads(m: DotMask): Pair<Double, Double> {
        var x = 0.0; var y = 0.0; var n = 0
        for (r in 0 until m.rows) for (c in 0 until m.cols) if (m[c, r]) { x += c; y += r; n++ }
        return Pair(x / n - (m.cols - 1) / 2.0, y / n - (m.rows - 1) / 2.0)
    }

    @Test
    fun `the arrow points where the wind blows to`() {
        for (d in listOf(0.0, 45.0, 90.0, 135.0, 180.0, 225.0, 270.0, 315.0)) println("from $d\n${ascii(WindArrow.mask(d))}\n")
        // The head holds most dots, so their centre leans where the arrow points.
        val westerly = heads(WindArrow.mask(270.0))
        assertTrue(westerly.first > 0.3 && kotlin.math.abs(westerly.second) < 0.2, "westerly $westerly")
        val northerly = heads(WindArrow.mask(0.0))
        assertTrue(northerly.second > 0.3 && kotlin.math.abs(northerly.first) < 0.2, "northerly $northerly")
        val southwesterly = heads(WindArrow.mask(225.0))
        assertTrue(southwesterly.first > 0.2 && southwesterly.second < -0.2, "southwesterly $southwesterly")
    }

    @Test
    fun `wind steers and speeds up the fall`() {
        val calm = Fall.velocity(random = 0.5f, windSpeed = 0.0, windFrom = null)
        assertEquals(0f, calm.first)
        val westerly = Fall.velocity(0.5f, 10.0, 270.0)
        assertTrue(westerly.first > 3f, "blows right: $westerly")
        assertTrue(westerly.second > calm.second, "faster")
        val easterly = Fall.velocity(0.5f, 10.0, 90.0)
        assertTrue(easterly.first < -3f, "blows left: $easterly")
        // A northerly has no east–west part: straight down, just faster.
        assertTrue(kotlin.math.abs(Fall.velocity(0.5f, 10.0, 0.0).first) < 1e-4f)
        // Calm rain is a vertical streak.
        val m = Fall.mask(count = 1, frame = 4, cols = 180, rows = 400)
        val cols = (0 until 180).filter { c -> (0 until 400).any { m[c, it] } }
        assertEquals(1, cols.size)
    }
}
