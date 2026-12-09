package io.github.t000re.vaer

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import java.util.BitSet
import kotlin.random.Random

/**
 * Ordered (Bayer 8×8) dithering on a grid of 6 px cells with 4 px square dots: the tool's
 * only graphic language. Everything is computed as a [DotMask] first (pure, testable) and
 * then turned into one [Path] so a frame is a single draw call.
 */
object Dither {
    /** Cell pitch and dot size in design px (1080-wide screen). */
    const val CELL = 6f
    const val DOT = 4f

    /** Side of the threshold matrix: 64 levels, smoother ramps than 4×4's 16. */
    const val SIZE = 8

    /** Bayer matrices, built the standard recursive way: M(2n) = [4M, 4M+2; 4M+3, 4M+1]. */
    private fun bayer(size: Int): IntArray {
        var m = intArrayOf(0)
        var n = 1
        while (n < size) {
            val next = IntArray(4 * n * n)
            for (row in 0 until 2 * n) for (col in 0 until 2 * n) {
                val quadrant = intArrayOf(0, 2, 3, 1)[(row / n) * 2 + col / n]
                next[row * 2 * n + col] = 4 * m[(row % n) * n + col % n] + quadrant
            }
            m = next
            n *= 2
        }
        return m
    }

    private val BAYER8 = bayer(SIZE)
    private val BAYER4 = bayer(RADAR_SIZE)

    /** The radar map uses Bayer 4×4: 16 levels, enough for its five rain classes, in a coarser, calmer pattern. */
    const val RADAR_SIZE = 4

    /** Matrix offsets of the radar's four animation frames (spread over the 4×4 period). */
    val RADAR_FRAMES = listOf(0 to 0, 2 to 1, 1 to 3, 3 to 2)

    /** Threshold in (0, 1) for cell (col, row) of a [size]×[size] matrix (8 or 4), optionally shifted. */
    fun threshold(col: Int, row: Int, offsetX: Int = 0, offsetY: Int = 0, size: Int = SIZE): Float {
        val m = if (size == RADAR_SIZE) BAYER4 else BAYER8
        return (m[((row + offsetY) and (size - 1)) * size + ((col + offsetX) and (size - 1))] + 0.5f) / (size * size)
    }

    /**
     * Dots for a [cols]×[rows] grid where [density] gives 0..1 per cell. A dot is drawn
     * where density exceeds the (possibly shifted, possibly noisy) Bayer threshold.
     */
    inline fun mask(
        cols: Int,
        rows: Int,
        offsetX: Int = 0,
        offsetY: Int = 0,
        noise: Random? = null,
        noiseAmplitude: Float = 0.05f,
        size: Int = SIZE,
        density: (col: Int, row: Int) -> Float,
    ): DotMask {
        val mask = DotMask(cols, rows)
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                val d = density(col, row)
                if (d <= 0f) continue
                var t = threshold(col, row, offsetX, offsetY, size)
                if (noise != null) t += (noise.nextFloat() * 2f - 1f) * noiseAmplitude
                if (d > t) mask[col, row] = true
            }
        }
        return mask
    }
}

/** Which cells of a grid have a dot. */
class DotMask(val cols: Int, val rows: Int) {
    private val bits = BitSet(cols * rows)

    operator fun get(col: Int, row: Int): Boolean =
        col in 0 until cols && row in 0 until rows && bits[row * cols + col]

    operator fun set(col: Int, row: Int, on: Boolean) {
        if (col in 0 until cols && row in 0 until rows) bits[row * cols + col] = on
    }

    val count: Int get() = bits.cardinality()

    /** Union with another mask of the same size. */
    fun or(other: DotMask): DotMask {
        require(other.cols == cols && other.rows == rows)
        bits.or(other.bits)
        return this
    }

    /** Removes every dot that [other] (same size) has set. */
    fun andNot(other: DotMask): DotMask {
        require(other.cols == cols && other.rows == rows)
        bits.andNot(other.bits)
        return this
    }

    /** A new mask with every dot spread to its eight neighbours. */
    fun dilate(): DotMask {
        val out = DotMask(cols, rows)
        var i = bits.nextSetBit(0)
        while (i >= 0) {
            val col = i % cols
            val row = i / cols
            for (dy in -1..1) for (dx in -1..1) out[col + dx, row + dy] = true
            i = bits.nextSetBit(i + 1)
        }
        return out
    }

    /**
     * One path with a square per dot, in canvas px. By default a [Dither.DOT] square centred in
     * its cell; [inset] and [dotSize] (design px, from the cell's top-left corner) change that.
     * [scale] converts design px to canvas px; [originX]/[originY] are canvas px.
     */
    fun toPath(
        scale: Float,
        originX: Float = 0f,
        originY: Float = 0f,
        inset: Float = (Dither.CELL - Dither.DOT) / 2f,
        dotSize: Float = Dither.DOT,
    ): Path {
        val path = Path()
        val cell = Dither.CELL * scale
        val dot = dotSize * scale
        val inset = inset * scale
        var i = bits.nextSetBit(0)
        while (i >= 0) {
            val col = i % cols
            val row = i / cols
            val left = originX + col * cell + inset
            val top = originY + row * cell + inset
            path.addRect(Rect(left, top, left + dot, top + dot))
            i = bits.nextSetBit(i + 1)
        }
        return path
    }

    /** Like [toPath] in design px, but only the columns in [range]: a long mask drawn in pieces. */
    fun toPath(range: IntRange): Path {
        val path = Path()
        val inset = (Dither.CELL - Dither.DOT) / 2f
        for (row in 0 until rows) {
            for (col in range) {
                if (!this[col, row]) continue
                val left = col * Dither.CELL + inset
                val top = row * Dither.CELL + inset
                path.addRect(Rect(left, top, left + Dither.DOT, top + Dither.DOT))
            }
        }
        return path
    }
}
