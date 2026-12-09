package io.github.t000re.vaer

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Inflater

/**
 * Just enough PNG to read radar frames: 8-bit RGB, RGBA or palette images, not interlaced.
 * Plain JVM code (no BitmapFactory), so it runs in unit tests as on the phone.
 */
object Png {
    /** Pixels as 0xAARRGGBB, row by row from the top. */
    class Image(val width: Int, val height: Int, val argb: IntArray)

    fun decode(bytes: ByteArray): Image {
        val buf = ByteBuffer.wrap(bytes)
        require(buf.long == SIGNATURE) { "not a PNG" }
        var width = 0
        var height = 0
        var colorType = -1
        var palette = IntArray(0)
        var alpha = ByteArray(0)
        val idat = ByteArrayOutputStream()
        while (buf.remaining() >= 12) {
            val length = buf.int
            val type = buf.int
            val start = buf.position()
            when (type) {
                IHDR -> {
                    width = buf.int
                    height = buf.int
                    val depth = buf.get().toInt()
                    colorType = buf.get().toInt()
                    buf.get() // compression
                    buf.get() // filter
                    val interlace = buf.get().toInt()
                    require(depth == 8 && interlace == 0 && colorType in setOf(2, 3, 6)) {
                        "unsupported PNG (depth $depth, colour type $colorType, interlace $interlace)"
                    }
                }
                PLTE -> palette = IntArray(length / 3) { i ->
                    val o = start + i * 3
                    (bytes[o].u() shl 16) or (bytes[o + 1].u() shl 8) or bytes[o + 2].u()
                }
                TRNS -> alpha = bytes.copyOfRange(start, start + length)
                IDAT -> idat.write(bytes, start, length)
                IEND -> break
            }
            buf.position(start + length + 4) // skip the data and its CRC
        }
        require(width > 0 && height > 0) { "PNG without a header" }

        val channels = when (colorType) { 2 -> 3; 6 -> 4; else -> 1 }
        val stride = width * channels
        val raw = ByteArray((stride + 1) * height)
        Inflater().run {
            setInput(idat.toByteArray())
            var n = 0
            while (n < raw.size && !finished()) {
                val read = inflate(raw, n, raw.size - n)
                if (read == 0 && (needsInput() || needsDictionary())) break
                n += read
            }
            end()
            require(n == raw.size) { "PNG data too short" }
        }

        val argb = IntArray(width * height)
        var prev = ByteArray(stride)
        var line = ByteArray(stride)
        for (y in 0 until height) {
            val filter = raw[y * (stride + 1)].toInt()
            System.arraycopy(raw, y * (stride + 1) + 1, line, 0, stride)
            unfilter(filter, line, prev, channels)
            for (x in 0 until width) {
                val o = x * channels
                argb[y * width + x] = when (colorType) {
                    6 -> (line[o + 3].u() shl 24) or (line[o].u() shl 16) or (line[o + 1].u() shl 8) or line[o + 2].u()
                    2 -> (0xFF shl 24) or (line[o].u() shl 16) or (line[o + 1].u() shl 8) or line[o + 2].u()
                    else -> {
                        val i = line[o].u()
                        val a = if (i < alpha.size) alpha[i].u() else 0xFF
                        (a shl 24) or (if (i < palette.size) palette[i] else 0)
                    }
                }
            }
            val t = prev; prev = line; line = t
        }
        return Image(width, height, argb)
    }

    private fun unfilter(filter: Int, line: ByteArray, prev: ByteArray, bpp: Int) {
        for (i in line.indices) {
            val a = if (i >= bpp) line[i - bpp].u() else 0
            val b = prev[i].u()
            val c = if (i >= bpp) prev[i - bpp].u() else 0
            val add = when (filter) {
                0 -> 0
                1 -> a
                2 -> b
                3 -> (a + b) / 2
                4 -> paeth(a, b, c)
                else -> error("bad PNG filter $filter")
            }
            line[i] = (line[i].u() + add).toByte()
        }
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = kotlin.math.abs(p - a)
        val pb = kotlin.math.abs(p - b)
        val pc = kotlin.math.abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    private fun Byte.u() = toInt() and 0xFF

    private const val SIGNATURE = -0x76afb1b8f2f5e5f6L // 89 50 4E 47 0D 0A 1A 0A
    private const val IHDR = 0x49484452
    private const val PLTE = 0x504C5445
    private const val TRNS = 0x74524E53
    private const val IDAT = 0x49444154
    private const val IEND = 0x49454E44
}
