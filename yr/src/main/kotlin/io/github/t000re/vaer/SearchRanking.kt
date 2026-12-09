package io.github.t000re.vaer

import java.text.Normalizer

/**
 * How place search orders its results and guesses at typos. Pure; see tests.
 *
 * Order: first the places that have the very name asked for and are towns (10 000 people or
 * more) or Norwegian (Kartverket's places, which have no population); then everything that
 * starts with the query or is a letter or two off it, biggest first, so "Pariss" gives Paris
 * before Parissolo and "Osol" Oslo before a village called Osol; then the rest.
 */
object SearchRanking {
    /** A search result; [norwegian] for Kartverket's, which come without population. */
    data class Hit(
        val place: Place,
        val population: Long?,
        val norwegian: Boolean = false,
        /** Every name the place came back under, one per search language; ranked by the closest. */
        val names: List<String> = listOf(place.name),
    )

    /** Of a place's names, the one closest to [query]; the first (English) on a tie. */
    fun bestName(query: String, names: List<String>): String {
        val q = normalize(query)
        return names.distinct().minBy { name -> normalize(name).let { if (it.startsWith(q)) 0 else distance(q, it) } }
    }

    fun rank(query: String, hits: List<Hit>): List<Place> {
        val q = normalize(query)
        return hits.withIndex().sortedWith(
            compareBy<IndexedValue<Hit>> { tier(q, it.value) }
                .thenByDescending { it.value.population ?: -1L }
                .thenBy { hit -> (hit.value.names + hit.value.place.name).minOf { distance(q, normalize(it)) } }
                .thenBy { it.index },
        ).map { it.value.place }
    }

    /** True when no hit is a town with the query's very name: then it is worth guessing at typos. */
    fun needsSpellingHelp(query: String, hits: Collection<Hit>): Boolean {
        val q = normalize(query)
        return q.length >= MIN_GUESS_LENGTH && hits.none { tier(q, it) == MATCH }
    }

    /**
     * Prefixes to look up when the query may be misspelt: its first 3 letters (4 from 6 on),
     * and the same with two neighbouring letters swapped or one dropped ("Lodnon" → lod, odl,
     * ldo, lond, ldn, lon), so a typo early in the word still finds the place.
     */
    fun prefixVariants(query: String): List<String> {
        val q = query.trim().lowercase()
        val n = if (q.length >= 6) 4 else 3
        val head = q.take(n + 1)
        val variants = mutableListOf(q.take(n))
        for (i in 0 until minOf(n, head.length - 1)) {
            val swapped = head.toCharArray().also { val t = it[i]; it[i] = it[i + 1]; it[i + 1] = t }
            variants += String(swapped).take(n)
        }
        for (i in 1 until minOf(n, head.length)) variants += head.removeRange(i, i + 1).take(n)
        return variants.distinct().filter { it.length >= 3 }
    }

    /** Within one letter (up to 5 letters) or two of [query]: swapped, missing, extra or wrong letters. */
    fun closeSpelling(query: String, name: String): Boolean {
        val q = normalize(query)
        return distance(q, normalize(name)) <= if (q.length <= 5) 1 else 2
    }

    /** Lower case, accents off, ø → o, æ → ae, so "Tromso" finds Tromsø. */
    fun normalize(s: String): String =
        Normalizer.normalize(s.trim().lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace("ø", "o").replace("æ", "ae").replace("ß", "ss").replace("ł", "l")

    /** Damerau–Levenshtein (optimal string alignment): swaps of neighbours count once. */
    fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }

    private fun tier(q: String, hit: Hit): Int = (hit.names + hit.place.name).minOf { tier(q, hit, normalize(it)) }

    private fun tier(q: String, hit: Hit, name: String): Int {
        return when {
            name == q && (hit.norwegian || (hit.population ?: 0) >= TOWN) -> MATCH
            name.startsWith(q) || distance(q, name) <= if (q.length <= 5) 1 else 2 -> CLOSE
            else -> OTHER
        }
    }

    private const val MATCH = 0
    private const val CLOSE = 1
    private const val OTHER = 2
    private const val TOWN = 10_000L
    private const val MIN_GUESS_LENGTH = 4
}
