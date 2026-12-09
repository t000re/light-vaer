package io.github.t000re.vaer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.ui.LightThemeTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * The 360 × 264 weather illustrations, built from simple shapes (discs for the sun,
 * overlapping discs for clouds, short strokes for rays and rain) and dithered with the
 * same 6/4 px Bayer cells as the chart and the radar.
 */
object IllustrationArt {
    const val WIDTH = 360f
    const val HEIGHT = 264f
    val COLS = (WIDTH / Dither.CELL).toInt() // 60
    val ROWS = (HEIGHT / Dither.CELL).toInt() // 44

    /**
     * Frames in the lo-fi loop, shown [FRAME_MILLIS] apart (2.5 a second, 4.8 s a loop). Each
     * frame moves things by at most a cell: clouds drift half a cell either way, sun rays
     * breathe, rain falls a row per frame, snow half a row, fog bands slide, and the dither
     * itself grains a little (a few edge dots flip between frames).
     */
    const val FRAMES = 12
    const val FRAME_MILLIS = 400L

    fun mask(kind: Illustration, frame: Int = 0): DotMask {
        val f = Math.floorMod(frame, FRAMES)
        // One slow swing per loop, -1..1, and the same a quarter loop later.
        val swing = sin(2f * PI.toFloat() * f / FRAMES)
        val swing2 = cos(2f * PI.toFloat() * f / FRAMES)
        val shapes = Shapes(grain = kotlin.random.Random(f * 7919 + kind.ordinal))
        when (kind) {
            Illustration.CLEAR -> shapes.sun(cx = 30f, cy = 22f, r = 9f, breath = swing)
            Illustration.PARTLY_CLOUDY -> {
                // Front to back: the cloud hides the part of the sun behind it.
                shapes.cloud(cx = 26f + 0.6f * swing, cy = 28f, w = 34f, density = 0.7f)
                shapes.sun(cx = 37f, cy = 15f, r = 6.5f, breath = swing2)
            }
            Illustration.CLOUDY -> {
                shapes.cloud(cx = 26f + 0.6f * swing, cy = 26f, w = 40f, density = 0.72f)
                shapes.cloud(cx = 37f - 0.6f * swing, cy = 17f, w = 26f, density = 0.42f)
            }
            Illustration.RAIN -> {
                shapes.cloud(cx = 30f + 0.5f * swing, cy = 17f, w = 40f, density = 0.72f)
                shapes.streaks(count = 7, length = 3, seed = 3, fall = f)
            }
            Illustration.HEAVY_RAIN, Illustration.THUNDER -> {
                // Thunder flickers: the cloud lights up for one frame in the loop.
                val flash = kind == Illustration.THUNDER && f == 7
                shapes.cloud(cx = 30f + 0.5f * swing, cy = 17f, w = 40f, density = if (flash) 0.95f else 0.8f)
                shapes.streaks(count = 14, length = 5, seed = 7, fall = f)
            }
            Illustration.SNOW -> {
                shapes.cloud(cx = 30f + 0.5f * swing, cy = 17f, w = 40f, density = 0.72f)
                shapes.flakes(count = 6, seed = 5, frame = f)
            }
            // Sleet: a few streaks and a few flakes. Thunder still borrows heavy rain's art.
            Illustration.SLEET -> {
                shapes.cloud(cx = 30f + 0.5f * swing, cy = 17f, w = 40f, density = 0.72f)
                shapes.sleet(frame = f)
            }
            Illustration.FOG -> shapes.fog(drift = kotlin.math.round(swing).toInt())
            Illustration.CLEAR_NIGHT -> {
                shapes.moon(cx = 30f, cy = 22f, r = 12f)
                shapes.stars(frame = f)
            }
            Illustration.PARTLY_CLOUDY_NIGHT -> {
                shapes.cloud(cx = 26f + 0.6f * swing, cy = 28f, w = 34f, density = 0.7f)
                shapes.moon(cx = 39f, cy = 14f, r = 8.5f, biteLeft = true)
            }
            Illustration.CLEAR_TWILIGHT -> shapes.horizonSun(cx = 30f, horizon = 28f, r = 12f, line = 29, left = 6, right = 54)
            Illustration.PARTLY_CLOUDY_TWILIGHT -> {
                shapes.cloud(cx = 26f + 0.6f * swing, cy = 28f, w = 34f, density = 0.7f)
                shapes.horizonSun(cx = 41f, horizon = 18f, r = 8f, line = 19, left = 30, right = 56)
            }
        }
        return shapes.mask
    }

    /** Shapes are added front to back: each one hides what's added after it, with a one-cell gap. */
    private class Shapes(private val grain: kotlin.random.Random) {
        val mask = DotMask(COLS, ROWS)
        private val covered = DotMask(COLS, ROWS)

        /** Filled region with a given density, dithered. [density] gets cell centres in cell units. */
        fun fill(density: (x: Float, y: Float) -> Float) {
            val inside = mutableListOf<Pair<Int, Int>>()
            mask.or(
                Dither.mask(COLS, ROWS, noise = grain, noiseAmplitude = GRAIN) { col, row ->
                    val d = density(col + 0.5f, row + 0.5f)
                    if (d > 0f) inside += col to row
                    if (covered[col, row]) 0f else d
                },
            )
            inside.forEach { (col, row) ->
                for (dy in -1..1) for (dx in -1..1) covered[col + dx, row + dy] = true
            }
        }

        /** Solid dots along a straight stroke. */
        fun stroke(x0: Float, y0: Float, x1: Float, y1: Float) {
            val steps = (hypot(x1 - x0, y1 - y0) * 2).toInt().coerceAtLeast(1)
            for (k in 0..steps) {
                val t = k / steps.toFloat()
                val col = (x0 + (x1 - x0) * t).toInt()
                val row = (y0 + (y1 - y0) * t).toInt()
                if (!covered[col, row]) mask[col, row] = true
            }
        }

        /** [breath] -1..1: the straight rays and the diagonal ones take turns reaching a little further. */
        fun sun(cx: Float, cy: Float, r: Float, breath: Float = 0f) {
            fill { x, y -> if (hypot(x - cx, y - cy) <= r) 0.78f else 0f }
            for (k in 0 until 8) {
                val a = k * PI.toFloat() / 4f
                val c = cos(a)
                val s = sin(a)
                val reach = 1.8f + 0.14f * breath * (if (k % 2 == 0) 1f else -1f)
                stroke(cx + c * r * 1.4f, cy + s * r * 1.4f, cx + c * r * reach, cy + s * r * reach)
            }
        }

        /**
         * A crescent: a disc with a slightly smaller one taken out of its upper right, or its
         * upper left when [biteLeft] (so the thick side faces away from a cloud on the left).
         */
        fun moon(cx: Float, cy: Float, r: Float, biteLeft: Boolean = false) {
            val bx = cx + r * (if (biteLeft) -0.5f else 0.5f)
            val by = cy - r * 0.35f
            fill { x, y -> if (hypot(x - cx, y - cy) <= r && hypot(x - bx, y - by) > r * 0.8f) 0.78f else 0f }
        }

        /** Five single-dot stars around the moon; each blinks out for a couple of frames in turn. */
        fun stars(frame: Int) {
            listOf(8 to 9, 50 to 6, 53 to 27, 11 to 34, 46 to 39).forEachIndexed { i, (col, row) ->
                if ((frame + i * 5) % FRAMES >= 2 && !covered[col, row]) mask[col, row] = true
            }
        }

        /**
         * The sun just at the horizon: the top of a disc centred on [horizon], resting on a line
         * of dots in row [line] from [left] to [right]. No rays: the sun isn't up.
         */
        fun horizonSun(cx: Float, horizon: Float, r: Float, line: Int, left: Int, right: Int) {
            for (col in left..right) if (!covered[col, line]) mask[col, line] = true
            fill { x, y -> if (y < horizon && hypot(x - cx, y - horizon) <= r) 0.78f else 0f }
        }

        /** Three overlapping discs on a flat, rounded base. Denser towards the bottom. */
        fun cloud(cx: Float, cy: Float, w: Float, density: Float) {
            val discs = listOf(
                Triple(cx + 0.05f * w, cy - 0.12f * w, 0.26f * w),
                Triple(cx - 0.24f * w, cy + 0.02f * w, 0.18f * w),
                Triple(cx + 0.30f * w, cy + 0.04f * w, 0.16f * w),
            )
            val baseTop = cy + 0.02f * w
            val baseBottom = cy + 0.20f * w
            val radius = (baseBottom - baseTop) / 2f
            val left = cx - 0.42f * w + radius
            val right = cx + 0.46f * w - radius
            fill { x, y ->
                val inDisc = discs.any { (dx, dy, r) -> hypot(x - dx, y - dy) <= r && y <= baseBottom }
                val my = (baseTop + baseBottom) / 2f
                val inBase = y in baseTop..baseBottom && (
                    x in left..right ||
                        hypot(x - left, y - my) <= radius ||
                        hypot(x - right, y - my) <= radius
                    )
                if (!inDisc && !inBase) 0f else {
                    val top = cy - 0.38f * w
                    val depth = ((y - top) / (baseBottom - top)).coerceIn(0f, 1f)
                    density * (0.8f + 0.25f * depth)
                }
            }
        }

        /**
         * Slanted streaks under the cloud, falling [fall] rows (wrapping within their band). The
         * band is a whole number of rows that divides [FRAMES], so the loop is seamless.
         */
        fun streaks(count: Int, length: Int, seed: Int, fall: Int = 0) {
            val random = kotlin.random.Random(seed)
            val band = if (length <= 3) 6 else 4
            repeat(count) {
                val x0 = 16f + random.nextFloat() * 28f
                val y0 = random.nextFloat() * band
                val dy = (y0 + fall) % band
                val y = 31f + dy
                val x = x0 - dy * 0.35f
                stroke(x, y, x - length * 0.35f, y + length)
            }
        }

        /** Flakes drift down half a row per frame, over a 6-row band, and sway a cell. */
        fun flakes(count: Int, seed: Int, frame: Int = 0) {
            val random = kotlin.random.Random(seed)
            repeat(count) { i ->
                val sway = if ((frame / 3 + i) % 4 == 0) 1 else 0
                val x = (17 + random.nextInt(26)) + sway
                val y = (32 + (random.nextInt(6) + frame / 2) % 6)
                mask[x, y] = true
                mask[x - 1, y] = true
                mask[x + 1, y] = true
                mask[x, y - 1] = true
                mask[x, y + 1] = true
            }
        }

        /**
         * Streaks and flakes taking turns across the width, so they don't clump: streaks fall
         * a row per frame over a 6-row band, flakes half a row, as for rain and snow.
         */
        fun sleet(frame: Int) {
            for (i in 0 until 6) {
                val x = 19 + i * 5
                val offset = (i * 7) % 6
                if (i % 2 == 0) {
                    val dy = (offset + frame) % 6
                    stroke(x - dy * 0.35f, 31f + dy, x - dy * 0.35f - 1f, 34f + dy)
                } else {
                    val y = 32 + (offset + frame / 2) % 6
                    for ((dx, ddy) in listOf(0 to 0, -1 to 0, 1 to 0, 0 to -1, 0 to 1)) mask[x + dx, y + ddy] = true
                }
            }
        }

        /** [drift] -1..1 cells: alternate bands slide opposite ways, like mist moving. */
        fun fog(drift: Int = 0) {
            // Six bands, each a solid row with a lighter row above, offset like drifting mist.
            val bands = listOf(4 to 56, 8 to 54, 2 to 50, 6 to 56, 10 to 48, 4 to 52)
            bands.forEachIndexed { i, (start, end) ->
                val row = 9 + i * 5
                val shift = if (i % 2 == 0) drift else -drift
                for (col in start + shift until end + shift) {
                    mask[col, row] = col % 9 != 0
                    // The lighter row grains: a few of its dots drop out, different ones each frame.
                    if (col % 2 == 0 && grain.nextFloat() > 0.08f) mask[col, row - 1] = true
                }
            }
        }
    }
}

/** Threshold noise per frame: only dots right at the edge of a tone flip, a quiet grain. */
private const val GRAIN = 0.035f

/** The illustration, playing its [IllustrationArt.FRAMES]-frame loop while on screen. */
@Composable
fun WeatherIllustration(kind: Illustration, modifier: Modifier = Modifier) {
    val color = LightThemeTokens.colors.content
    val masks = remember(kind) { List(IllustrationArt.FRAMES) { IllustrationArt.mask(kind, it) } }
    var frame by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(IllustrationArt.FRAME_MILLIS)
            frame = (frame + 1) % IllustrationArt.FRAMES
        }
    }
    Canvas(modifier = modifier.size(360.dpx(), 264.dpx())) {
        drawPath(masks[frame].toPath(size.width / IllustrationArt.WIDTH), color)
    }
}
