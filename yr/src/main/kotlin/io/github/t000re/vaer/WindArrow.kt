package io.github.t000re.vaer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.ui.LightThemeTokens

/**
 * A wind arrow in the app's dots: [CELLS] × [CELLS] cells of 6 px, pointing where the wind
 * blows to, as on Yr (a westerly, from 270°, points right). Drawn by hand for north and
 * north-east and turned in quarter turns, so eight directions: at 7 × 7 dots a computed
 * rotation only gives blobs. Pure; see tests.
 */
object WindArrow {
    const val CELLS = 7
    const val SIZE = CELLS * Dither.CELL

    private val UP = listOf(
        "...#...",
        "..###..",
        ".#.#.#.",
        "...#...",
        "...#...",
        "...#...",
        "...#...",
    )
    private val UP_RIGHT = listOf(
        "...####",
        ".....##",
        "....#.#",
        "...#..#",
        "..#....",
        ".#.....",
        "#......",
    )

    /** The arrow for wind from [fromDegrees] (clockwise from north), to the nearest 45°. */
    fun mask(fromDegrees: Double): DotMask {
        val octant = Math.floorMod(Math.round((fromDegrees + 180) / 45).toInt(), 8)
        val art = if (octant % 2 == 0) UP else UP_RIGHT
        val turns = octant / 2 // quarter turns clockwise
        val mask = DotMask(CELLS, CELLS)
        for (r in 0 until CELLS) for (c in 0 until CELLS) {
            if (art[r][c] != '#') continue
            var x = c
            var y = r
            repeat(turns) { val nx = CELLS - 1 - y; y = x; x = nx }
            mask[x, y] = true
        }
        return mask
    }
}

/** The arrow in the secondary content colour; nothing when the direction is unknown. */
@Composable
fun WindArrowIcon(fromDegrees: Double?, modifier: Modifier = Modifier) {
    val color = LightThemeTokens.colors.content
    val mask = remember(fromDegrees) { fromDegrees?.let { WindArrow.mask(it) } }
    Canvas(modifier = modifier.size(WindArrow.SIZE.dpx())) {
        mask?.let { drawPath(it.toPath(size.width / WindArrow.SIZE), color) }
    }
}
