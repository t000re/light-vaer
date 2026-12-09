package io.github.t000re.vaer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The week view's icons, drawn for their size: [COLS] × [ROWS] cells of the same 6 px cell,
 * 4 px dot and Bayer 8×8 as the rest of the tool, so a week icon's dots are the chart's and
 * Today's. Not the illustration scaled down: at 18 × 13 cells each kind gets its own simple
 * figure (a disc and eight ray dots, a hand-drawn cloud, two to five streaks, plus-sign
 * flakes, a Z bolt). Pure; see tests.
 */
object WeekIcons {
    const val COLS = 18
    const val ROWS = 13
    const val WIDTH = COLS * Dither.CELL
    const val HEIGHT = ROWS * Dither.CELL

    fun mask(kind: Illustration): DotMask {
        val s = Sketch()
        when (kind) {
            Illustration.CLEAR -> s.sun(cx = 9f, cy = 6.5f, r = 3.4f, rays = 5.6f)
            Illustration.PARTLY_CLOUDY -> {
                s.shape(CLOUD, x = 1, y = 5, density = 0.5f)
                s.sun(cx = 12.5f, cy = 4.5f, r = 2.6f, rays = 4.2f)
            }
            Illustration.CLOUDY -> {
                s.shape(CLOUD, x = 1, y = 5, density = 0.55f)
                s.shape(SMALL_CLOUD, x = 9, y = 1, density = 0.25f)
            }
            Illustration.RAIN -> {
                s.shape(CLOUD, x = 2, y = 1, density = 0.5f)
                s.streaks(listOf(5, 9, 13), top = 9, length = 3)
            }
            Illustration.HEAVY_RAIN -> {
                s.shape(CLOUD, x = 2, y = 1, density = 0.7f)
                s.streaks(listOf(4, 7, 10, 13, 16), top = 9, length = 4)
            }
            Illustration.THUNDER -> {
                s.shape(CLOUD, x = 2, y = 0, density = 0.7f)
                s.streaks(listOf(5, 15), top = 9, length = 2)
                s.bolt(x = 8, top = 7)
            }
            Illustration.SNOW -> {
                s.shape(CLOUD, x = 2, y = 1, density = 0.5f)
                s.flake(5, 10)
                s.flake(9, 11)
                s.flake(13, 10)
            }
            Illustration.SLEET -> {
                s.shape(CLOUD, x = 2, y = 1, density = 0.5f)
                s.streaks(listOf(6, 14), top = 9, length = 3)
                s.flake(10, 11)
            }
            Illustration.FOG -> s.fog()
            Illustration.CLEAR_NIGHT -> {
                s.moon(cx = 9f, cy = 6.5f, r = 4.6f)
                s.star(3, 9)
                s.star(15, 2)
            }
            Illustration.PARTLY_CLOUDY_NIGHT -> {
                s.shape(CLOUD, x = 1, y = 5, density = 0.5f)
                s.moon(cx = 13f, cy = 4f, r = 3.8f, biteLeft = true)
            }
            Illustration.CLEAR_TWILIGHT -> s.horizonSun(cx = 9f, horizon = 9f, r = 4.2f, line = 10, left = 2, right = 15)
            Illustration.PARTLY_CLOUDY_TWILIGHT -> {
                s.shape(CLOUD, x = 1, y = 5, density = 0.5f)
                s.horizonSun(cx = 13.5f, horizon = 5f, r = 3f, line = 6, left = 9, right = 17)
            }
        }
        return s.mask
    }

    /** 14 × 7: a small bump on the left, a big one right of centre, a flat rounded base. */
    private val CLOUD = listOf(
        "......####....",
        ".....######...",
        "..##.#######..",
        ".############.",
        "##############",
        "##############",
        ".############.",
    )

    /** 9 × 5, for the cloud behind. */
    private val SMALL_CLOUD = listOf(
        "...###...",
        "..#####..",
        ".#######.",
        "#########",
        ".#######.",
    )

    /**
     * Shapes added front to back; each hides what comes after it, with a one-cell gap. A
     * filled shape has a solid edge and Bayer 8×8 inside: at this size dithering the edge too
     * would break the silhouette up.
     */
    private class Sketch {
        val mask = DotMask(COLS, ROWS)
        private val covered = DotMask(COLS, ROWS)

        private fun fill(inside: (col: Int, row: Int) -> Boolean, density: Float) {
            val cells = DotMask(COLS, ROWS)
            for (r in 0 until ROWS) for (c in 0 until COLS) if (inside(c, r) && !covered[c, r]) cells[c, r] = true
            for (r in 0 until ROWS) for (c in 0 until COLS) {
                if (!cells[c, r]) continue
                val edge = !cells[c - 1, r] || !cells[c + 1, r] || !cells[c, r - 1] || !cells[c, r + 1] ||
                    c == 0 || r == 0 || c == COLS - 1 || r == ROWS - 1
                if (edge || density > Dither.threshold(c, r)) mask[c, r] = true
            }
            for (r in 0 until ROWS) for (c in 0 until COLS) if (inside(c, r)) {
                for (dy in -1..1) for (dx in -1..1) covered[c + dx, r + dy] = true
            }
        }

        private fun dot(col: Int, row: Int) {
            if (!covered[col, row]) mask[col, row] = true
        }

        /** A hand-drawn [art] silhouette with its top-left at ([x], [y]). */
        fun shape(art: List<String>, x: Int, y: Int, density: Float) =
            fill({ c, r -> art.getOrNull(r - y)?.getOrNull(c - x) == '#' }, density)

        /** A disc and a dot [rays] cells out in eight directions. */
        fun sun(cx: Float, cy: Float, r: Float, rays: Float) {
            fill({ c, row -> hypot(c + 0.5f - cx, row + 0.5f - cy) <= r }, 0.5f)
            for (k in 0 until 8) {
                val a = k * PI.toFloat() / 4f
                dot(floor(cx + cos(a) * rays), floor(cy + sin(a) * rays))
            }
        }

        /**
         * A crescent: a disc with a slightly smaller one taken out of its upper right, or its
         * upper left when [biteLeft] (so the thick side faces away from a cloud on the left).
         */
        fun moon(cx: Float, cy: Float, r: Float, biteLeft: Boolean = false) {
            val bx = cx + r * (if (biteLeft) -0.5f else 0.5f)
            val by = cy - r * 0.35f
            fill({ c, row ->
                val x = c + 0.5f
                val y = row + 0.5f
                hypot(x - cx, y - cy) <= r && hypot(x - bx, y - by) > r * 0.8f
            }, 0.5f)
        }

        /** A single dot. */
        fun star(col: Int, row: Int) = dot(col, row)

        /**
         * The sun just at the horizon: the top of a disc centred on [horizon], resting on a line
         * of dots in row [line] from [left] to [right]. No rays: the sun isn't up.
         */
        fun horizonSun(cx: Float, horizon: Float, r: Float, line: Int, left: Int, right: Int) {
            for (c in left..right) dot(c, line)
            fill({ c, row -> row + 0.5f < horizon && hypot(c + 0.5f - cx, row + 0.5f - horizon) <= r }, 0.5f)
        }

        /** Solid streaks slanting down to the left, a cell across for every two down. */
        fun streaks(columns: List<Int>, top: Int, length: Int) {
            columns.forEachIndexed { i, x ->
                val start = top + i % 2 // staggered
                for (k in 0 until length) dot(x - (k + 1) / 2, start + k)
            }
        }

        /** A plus sign. */
        fun flake(col: Int, row: Int) {
            for ((dx, dy) in listOf(0 to 0, -1 to 0, 1 to 0, 0 to -1, 0 to 1)) dot(col + dx, row + dy)
        }

        /** A Z-shaped bolt out of the cloud, in front of it with a one-cell black gap around. */
        fun bolt(x: Int, top: Int) {
            val cells = listOf(2 to 0, 1 to 1, 0 to 2, 1 to 2, 2 to 2, 2 to 3, 1 to 4, 0 to 5).map { (dx, dy) -> x + dx to top + dy }
            for ((c, r) in cells) for (dy in -1..1) for (dx in -1..1) mask[c + dx, r + dy] = false
            for ((c, r) in cells) mask[c, r] = true
        }

        /** Four bands, each a solid line with a sparser line above, staggered like drifting mist. */
        fun fog() {
            val bands = listOf(2 to 15, 4 to 17, 1 to 14, 3 to 16)
            bands.forEachIndexed { i, (start, end) ->
                val row = 2 + i * 3
                for (col in start until end) {
                    mask[col, row] = true
                    if ((col + i) % 2 == 0) mask[col, row - 1] = true
                }
            }
        }

        private fun floor(v: Float) = kotlin.math.floor(v).roundToInt()
    }
}

/** A week icon, [WeekIcons.WIDTH] × [WeekIcons.HEIGHT] design px, in the content colour. */
@Composable
fun WeekIcon(kind: Illustration, modifier: Modifier = Modifier) {
    val color = LightThemeTokens.colors.content
    val mask = remember(kind) { WeekIcons.mask(kind) }
    Canvas(modifier = modifier.size(WeekIcons.WIDTH.dpx(), WeekIcons.HEIGHT.dpx())) {
        drawPath(mask.toPath(size.width / WeekIcons.WIDTH), color)
    }
}
