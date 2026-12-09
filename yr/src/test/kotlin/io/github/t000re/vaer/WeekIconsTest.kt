package io.github.t000re.vaer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WeekIconsTest {
    @Test
    fun `every kind has its own icon on the 18 by 13 grid`() {
        val masks = Illustration.entries.associateWith { WeekIcons.mask(it) }
        for ((kind, m) in masks) {
            println("$kind\n" + (0 until m.rows).joinToString("\n") { r -> (0 until m.cols).joinToString("") { if (m[it, r]) "#" else "." } } + "\n")
            assertEquals(18, m.cols)
            assertEquals(13, m.rows)
            assertTrue(m.count in 20..180, "$kind has ${m.count} dots")
        }
        val distinct = masks.values.map { m -> (0 until m.rows).joinToString { r -> (0 until m.cols).joinToString("") { if (m[it, r]) "#" else "." } } }.toSet()
        assertEquals(Illustration.entries.size, distinct.size)
    }
}
