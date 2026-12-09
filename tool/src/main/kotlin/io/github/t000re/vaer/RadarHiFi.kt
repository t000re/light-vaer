package io.github.t000re.vaer

import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The hi-fi map (double tap): rain as an amplitude halftone, square dots on the 6 px grid
 * whose size follows the rain, so it grades smoothly from a speck in drizzle to solid white in
 * a downpour, the look of a newspaper photo. Time moves a minute at a time: each minute blends
 * the two 5-minute frames around it. Pure; see tests. Pixels are drawn at design px
 * (1080 × 720), ARGB, transparent where it is dry.
 */
object RadarHiFi {
    const val CELL = 6
    val COLS = (RadarMap.WIDTH / CELL).toInt() // 180
    val ROWS = (RadarMap.HEIGHT / CELL).toInt() // 120

    /** Dot area is level^CONTRAST: drizzle shrinks to specks, a downpour stays solid. */
    private const val CONTRAST = 1.6f
    const val WIDTH = 1080
    const val HEIGHT = 960

    /** Below this level a cell stays empty, so dry land doesn't shimmer. */
    private const val MIN_LEVEL = 0.02f

    /**
     * Levels [minute] minutes into the timeline (0 … 180) from 5-minute [frames]: the frame
     * before, blended with the one after by how far between them the minute is. A missing
     * neighbour falls back to the one that is there; null if neither is.
     */
    fun levelsAt(frames: List<FloatArray?>, minute: Int, into: FloatArray? = null): FloatArray? {
        val k = minute / RadarMap.STEP_MINUTES
        val f = (minute % RadarMap.STEP_MINUTES) / RadarMap.STEP_MINUTES.toFloat()
        val a = frames.getOrNull(k)
        val b = frames.getOrNull(k + 1)
        if (a == null || f == 0f || b == null) return a ?: b.takeIf { f > 0f }
        val out = into ?: FloatArray(a.size)
        for (i in out.indices) out[i] = a[i] + (b[i] - a[i]) * f
        return out
    }

    /**
     * Draws [levels] (one per 6 px map cell) into [pixels] (WIDTH × HEIGHT): each 4 px cell
     * gets a square centred in it whose area is the rain's level, sampled bilinearly from the
     * map cells, with anti-aliased edges, in [rgb] with alpha by coverage. [scale], one factor
     * per map cell, shrinks the rain where the map wants room (0 clears the cell), so the rain
     * stops in whole dots rather than cut ones.
     */
    fun render(levels: FloatArray, pixels: IntArray, rgb: Int, scale: FloatArray? = null) {
        java.util.Arrays.fill(pixels, 0)
        val color = rgb and 0xFFFFFF
        val cells = CELL / Dither.CELL // map cells per hi-fi cell
        val coverX = FloatArray(CELL)
        val coverY = FloatArray(CELL)
        for (cy in 0 until ROWS) {
            for (cx in 0 until COLS) {
                var level = sample(levels, (cx + 0.5f) * cells - 0.5f, (cy + 0.5f) * cells - 0.5f)
                if (scale != null) level *= scale[(cy * cells).toInt().coerceAtMost(RadarMap.ROWS - 1) * RadarMap.COLS + (cx * cells).toInt().coerceAtMost(RadarMap.COLS - 1)]
                if (level < MIN_LEVEL) continue
                val side = CELL * sqrt(level.pow(CONTRAST))
                val lo = (CELL - side) / 2f
                val hi = lo + side
                for (i in 0 until CELL) {
                    // How much of pixel i (i … i + 1 within the cell) the square covers.
                    coverX[i] = (minOf(hi, i + 1f) - maxOf(lo, i.toFloat())).coerceIn(0f, 1f)
                    coverY[i] = coverX[i]
                }
                val x0 = cx * CELL
                val y0 = cy * CELL
                for (j in 0 until CELL) {
                    val cyj = coverY[j]
                    if (cyj <= 0f) continue
                    val row = (y0 + j) * WIDTH + x0
                    for (i in 0 until CELL) {
                        val a = (coverX[i] * cyj * 255f + 0.5f).toInt()
                        if (a > 0) pixels[row + i] = (a shl 24) or color
                    }
                }
            }
        }
    }

    /** Bilinear level at fractional map cell (x, y), clamped to the edges. */
    private fun sample(levels: FloatArray, x: Float, y: Float): Float {
        val cols = RadarMap.COLS
        val rows = RadarMap.ROWS
        val xc = x.coerceIn(0f, cols - 1f)
        val yc = y.coerceIn(0f, rows - 1f)
        val x0 = xc.toInt().coerceAtMost(cols - 2)
        val y0 = yc.toInt().coerceAtMost(rows - 2)
        val fx = xc - x0
        val fy = yc - y0
        val i = y0 * cols + x0
        val top = levels[i] + (levels[i + 1] - levels[i]) * fx
        val bottom = levels[i + cols] + (levels[i + cols + 1] - levels[i + cols]) * fx
        return top + (bottom - top) * fy
    }
}

/**
 * The lo-fi rain drawn into the same 1080 × 720 bitmap as [RadarHiFi], so it can play a
 * minute at a time at the same 15 frames a second: each map cell's level is put into
 * [RadarMap.densityOfLevel]'s five classes and dithered with Bayer 4×4 (shifted by the
 * flicker phase's offset, with a little threshold noise in phases after the first, as the
 * map always has), a 4 px dot in the cell's top-left. Pure; see tests.
 */
object RadarLoFi {
    fun mask(levels: FloatArray, phase: Int = 0): DotMask {
        val (ox, oy) = Dither.RADAR_FRAMES[Math.floorMod(phase, Dither.RADAR_FRAMES.size)]
        return Dither.mask(
            RadarMap.COLS, RadarMap.ROWS, ox, oy,
            noise = if (phase % Dither.RADAR_FRAMES.size == 0) null else kotlin.random.Random(phase * 7919 + levels.size),
            size = Dither.RADAR_SIZE,
        ) { col, row -> RadarMap.densityOfLevel(levels[row * RadarMap.COLS + col]) }
    }

    fun render(levels: FloatArray, pixels: IntArray, rgb: Int, phase: Int = 0) {
        java.util.Arrays.fill(pixels, 0)
        val color = rgb or (0xFF shl 24)
        val mask = mask(levels, phase)
        val cell = Dither.CELL.toInt()
        val dot = Dither.DOT.toInt()
        for (row in 0 until RadarMap.ROWS) for (col in 0 until RadarMap.COLS) {
            if (!mask[col, row]) continue
            for (j in 0 until dot) {
                val start = (row * cell + j) * RadarHiFi.WIDTH + col * cell
                java.util.Arrays.fill(pixels, start, start + dot, color)
            }
        }
    }
}
