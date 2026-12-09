package io.github.t000re.vaer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchRankingTest {
    private fun hit(name: String, population: Long?, detail: String = "") = SearchRanking.Hit(Place(0.0, 0.0, name, detail), population)

    @Test
    fun `the biggest exact match comes first`() {
        val hits = listOf(hit("Roma", 905, "Sweden"), hit("Romania", 19_020_271), hit("Roma", 2_318_895, "Italy"), hit("Roma", null, "Spain"))
        assertEquals(listOf("Italy", "", "Sweden", "Spain"), SearchRanking.rank("roma", hits).map { it.detail })
    }

    @Test
    fun `a big place a letter off beats a tiny one with the very name`() {
        val pariss = listOf(hit("Parissolo", 19, "Liguria"), hit("Paris", 2_138_551, "France"))
        assertEquals("France", SearchRanking.rank("Pariss", pariss).first().detail)
        val osol = listOf(hit("Osol", null, "Papua New Guinea"), hit("Oslo", 1_082_575, "Norway"))
        assertEquals("Norway", SearchRanking.rank("Osol", osol).first().detail)
        assertTrue(SearchRanking.needsSpellingHelp("Osol", osol.take(1)))
        val sola = listOf(hit("Solapur", 951_118), SearchRanking.Hit(Place(0.0, 0.0, "Sola", "Rogaland"), null, norwegian = true))
        assertEquals("Rogaland", SearchRanking.rank("Sola", sola).first().detail)
    }

    @Test
    fun `a misspelt name finds the place a letter or two off`() {
        val hits = listOf(hit("Stavn", null, "Gard"), hit("Stavanger", null, "By"), hit("Stavropol", 450_000))
        assertEquals("By", SearchRanking.rank("Stavnager", hits).first().detail)
        assertTrue(SearchRanking.closeSpelling("Lodnon", "London"))
        assertTrue(SearchRanking.closeSpelling("Trondhiem", "Trondheim"))
        assertTrue(SearchRanking.closeSpelling("Tromso", "Tromsø"))
        assertFalse(SearchRanking.closeSpelling("Osol", "Osaka"))
        assertEquals(1, SearchRanking.distance("stavnager", "stavanger"))
    }

    @Test
    fun `typos early in the word still give a prefix that finds the place`() {
        assertTrue("lond" in SearchRanking.prefixVariants("Lodnon"))
        assertTrue("osl" in SearchRanking.prefixVariants("Osol"))
        assertTrue("berg" in SearchRanking.prefixVariants("Bregen"))
        assertTrue(SearchRanking.needsSpellingHelp("Berln", listOf(hit("Bern", 1))))
        assertFalse(SearchRanking.needsSpellingHelp("Berlin", listOf(hit("Berlin", 3_600_000))))
    }

    @Test
    fun `a place is found and shown under the name that was searched for`() {
        val munich = SearchRanking.Hit(Place(0.0, 0.0, "Munich", "Bavaria"), 1_505_005, names = listOf("Munich", "München"))
        val hits = listOf(hit("Muncie", 65_000), munich)
        assertEquals("Bavaria", SearchRanking.rank("Munchen", hits).first().detail)
        assertEquals("München", SearchRanking.bestName("Munchen", munich.names))
        assertEquals("Munich", SearchRanking.bestName("Muni", munich.names))
    }
}
