package io.github.t000re.vaer

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.Inflater
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow

/** Observed radar scans from one network, fetched for an area around the map. */
interface ScanSource {
    /** Seconds between scans. */
    val cadence: Long

    /** True when a scan is the same raster whatever area or detail is asked for (OPERA's tiles). */
    val fixedGrid: Boolean

    /** The newest published scan time, or null if none is found. */
    suspend fun latest(now: Instant): Instant?

    /** The scan at [time] over [bounds], about [kmPerPixel] apart; null if it isn't there. */
    suspend fun scan(time: Instant, bounds: GeoBounds, kmPerPixel: Double): RasterField?
}

/**
 * EUMETNET OPERA's pan-European rain-rate composite (CC BY 4.0), every 15 minutes, from the
 * open radar archive on EUMETSAT's S3. Each scan is a cloud-optimised GeoTIFF: 2 km pixels in
 * 512 × 512 tiles, deflate, two float32 samples per pixel (rain rate in mm/h, quality). Only
 * the 8 KB header and the tiles under the map are read, with range requests.
 */
class OperaApi(private val client: HttpClient = MetApi.defaultClient()) : ScanSource {
    override val cadence = 15 * 60L
    override val fixedGrid = true
    private val layouts = LinkedHashMap<Long, TiffLayout?>()

    override suspend fun latest(now: Instant): Instant? {
        // Scans appear about 13 minutes after their time; try the last 90 minutes, newest first.
        val newest = floorTo(now.minusSeconds(10 * 60), cadence)
        for (k in 0..6) {
            val time = newest.minusSeconds(k * cadence)
            if (layout(time) != null) return time
        }
        return null
    }

    override suspend fun scan(time: Instant, bounds: GeoBounds, kmPerPixel: Double): OperaField? {
        val layout = layout(time) ?: return null
        var xMin = Double.MAX_VALUE; var xMax = -Double.MAX_VALUE
        var yMin = Double.MAX_VALUE; var yMax = -Double.MAX_VALUE
        for ((lat, lon) in bounds.edgePoints()) {
            val (x, y) = OperaGrid.pixel(lat, lon)
            xMin = minOf(xMin, x); xMax = maxOf(xMax, x)
            yMin = minOf(yMin, y); yMax = maxOf(yMax, y)
        }
        val col0 = (floor(xMin).toInt() - 1).coerceAtLeast(0)
        val col1 = (ceil(xMax).toInt() + 1).coerceAtMost(layout.width - 1)
        val row0 = (floor(yMin).toInt() - 1).coerceAtLeast(0)
        val row1 = (ceil(yMax).toInt() + 1).coerceAtMost(layout.height - 1)
        if (col0 > col1 || row0 > row1) return null
        val w = col1 - col0 + 1
        val h = row1 - row0 + 1
        val values = FloatArray(w * h) { Float.NaN }
        val across = (layout.width + layout.tileWidth - 1) / layout.tileWidth
        for (ty in row0 / layout.tileHeight..row1 / layout.tileHeight) {
            for (tx in col0 / layout.tileWidth..col1 / layout.tileWidth) {
                val index = ty * across + tx
                val start = layout.offsets[index]
                val compressed = range(url(time), start, start + layout.counts[index] - 1) ?: return null
                withContext(Dispatchers.Default) {
                    val floats = inflate(compressed, layout.tileWidth * layout.tileHeight * layout.samples * 4)
                        .order(layout.order).asFloatBuffer()
                    for (row in maxOf(row0, ty * layout.tileHeight)..minOf(row1, (ty + 1) * layout.tileHeight - 1)) {
                        val py = row - ty * layout.tileHeight
                        for (col in maxOf(col0, tx * layout.tileWidth)..minOf(col1, (tx + 1) * layout.tileWidth - 1)) {
                            val px = col - tx * layout.tileWidth
                            val v = floats.get((py * layout.tileWidth + px) * layout.samples)
                            values[(row - row0) * w + (col - col0)] = when {
                                v.isNaN() -> 0f // "undetect": the radar looked and saw no rain
                                v < -1e5f -> Float.NaN // fill: no radar covers this pixel
                                else -> v.coerceAtLeast(0f)
                            }
                        }
                    }
                }
            }
        }
        return OperaField(time, col0, row0, w, h, values)
    }

    private suspend fun layout(time: Instant): TiffLayout? {
        val key = time.epochSecond
        if (layouts.containsKey(key)) return layouts[key]
        val head = range(url(time), 0, HEADER_BYTES - 1L)
        val layout = head?.let { TiffLayout.parse(it) }
        // Remember misses only briefly: a scan that isn't there yet will be soon.
        if (layout != null) {
            layouts[key] = layout
            while (layouts.size > 12) layouts.remove(layouts.keys.first())
        }
        return layout
    }

    private suspend fun range(url: String, from: Long, to: Long): ByteArray? {
        val response = client.get(url) { header(HttpHeaders.Range, "bytes=$from-$to") }
        return when (response.status) {
            HttpStatusCode.PartialContent, HttpStatusCode.OK -> response.bodyAsBytes()
            HttpStatusCode.NotFound, HttpStatusCode.Forbidden -> null
            else -> error("OPERA ${response.status.value}")
        }
    }

    private fun inflate(bytes: ByteArray, size: Int): ByteBuffer {
        val out = ByteArray(size)
        Inflater().run {
            setInput(bytes)
            var n = 0
            while (n < size && !finished()) {
                val read = inflate(out, n, size - n)
                if (read == 0 && (needsInput() || needsDictionary())) break
                n += read
            }
            end()
            check(n == size) { "OPERA tile too short: $n of $size bytes" }
        }
        return ByteBuffer.wrap(out)
    }

    companion object {
        private const val BASE = "https://s3.r1.cloud.eumetsat.int/openradar-24h"
        private const val HEADER_BYTES = 8192
        private val DAY = DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(ZoneOffset.UTC)
        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmm").withZone(ZoneOffset.UTC)
        fun url(time: Instant) = "$BASE/${DAY.format(time)}/OPERA/COMP/OPERA@${STAMP.format(time)}@0@RATE.tiff"
    }
}

/** The parts of a tiled TIFF header needed to fetch tiles: size, tiling, and where each tile is. */
class TiffLayout(
    val order: ByteOrder,
    val width: Int,
    val height: Int,
    val tileWidth: Int,
    val tileHeight: Int,
    val samples: Int,
    val offsets: LongArray,
    val counts: IntArray,
) {
    companion object {
        /** Parses a classic TIFF header from its first bytes; the tile tables must be inside them. */
        fun parse(bytes: ByteArray): TiffLayout {
            val buf = ByteBuffer.wrap(bytes)
            buf.order(
                when (String(bytes, 0, 2, Charsets.US_ASCII)) {
                    "II" -> ByteOrder.LITTLE_ENDIAN
                    "MM" -> ByteOrder.BIG_ENDIAN
                    else -> error("not a TIFF")
                },
            )
            require(buf.getShort(2).toInt() == 42) { "not a classic TIFF" }
            val ifd = buf.getInt(4)
            val count = buf.getShort(ifd).toInt() and 0xFFFF
            val tags = HashMap<Int, LongArray>()
            for (i in 0 until count) {
                val e = ifd + 2 + i * 12
                val tag = buf.getShort(e).toInt() and 0xFFFF
                val type = buf.getShort(e + 2).toInt()
                val n = buf.getInt(e + 4)
                val size = when (type) { 3 -> 2; 4 -> 4; else -> continue }
                val at = if (n * size <= 4) e + 8 else buf.getInt(e + 8)
                require(at + n * size <= bytes.size) { "TIFF tag $tag lies beyond the header" }
                tags[tag] = LongArray(n) { k ->
                    if (size == 2) (buf.getShort(at + k * 2).toLong() and 0xFFFF) else (buf.getInt(at + k * 4).toLong() and 0xFFFFFFFFL)
                }
            }
            fun one(tag: Int) = tags[tag]?.firstOrNull()?.toInt() ?: error("TIFF tag $tag missing")
            require(one(259) == 8) { "OPERA tiles are expected to be deflate-compressed" }
            require((tags[317]?.firstOrNull() ?: 1L) == 1L) { "TIFF predictors are not supported" }
            require(tags[339]?.all { it == 3L } != false) { "OPERA samples are expected to be floats" }
            require((tags[284]?.firstOrNull() ?: 1L) == 1L) { "OPERA samples are expected to be interleaved" }
            return TiffLayout(
                order = buf.order(),
                width = one(256),
                height = one(257),
                tileWidth = one(322),
                tileHeight = one(323),
                samples = tags[277]?.firstOrNull()?.toInt() ?: 1,
                offsets = tags[324] ?: error("TIFF tile offsets missing"),
                counts = (tags[325] ?: error("TIFF tile sizes missing")).map { it.toInt() }.toIntArray(),
            )
        }
    }
}

/**
 * NOAA's NEXRAD base reflectivity composite for the contiguous US, every 5 minutes, through
 * the Iowa Environmental Mesonet's time-enabled WMS. Each frame is a small PNG in plain lat/lon,
 * one colour per 0.5 dBZ step, turned back into rain rates with [NexradColors].
 */
class IemApi(private val client: HttpClient = MetApi.defaultClient()) : ScanSource {
    override val cadence = 5 * 60L
    override val fixedGrid = false

    override suspend fun latest(now: Instant): Instant? {
        val response = client.get(LATEST)
        if (response.status != HttpStatusCode.OK) return null
        val valid = Regex(""""valid"\s*:\s*"([^"]+)"""").find(response.bodyAsText())?.groupValues?.get(1) ?: return null
        return runCatching { Instant.parse(valid) }.getOrNull()
    }

    override suspend fun scan(time: Instant, bounds: GeoBounds, kmPerPixel: Double): LatLonField? {
        val midLat = (bounds.latMin + bounds.latMax) / 2
        val width = ceil((bounds.lonMax - bounds.lonMin) * KM_PER_DEGREE * cos(Math.toRadians(midLat)) / kmPerPixel)
            .toInt().coerceIn(16, MAX_PIXELS)
        val height = ceil((bounds.latMax - bounds.latMin) * KM_PER_DEGREE / kmPerPixel).toInt().coerceIn(16, MAX_PIXELS)
        val response = client.get(url(time, bounds, width, height))
        if (response.status != HttpStatusCode.OK) return null
        val bytes = response.bodyAsBytes()
        return withContext(Dispatchers.Default) {
            val image = Png.decode(bytes)
            LatLonField(time, bounds, image.width, image.height, NexradColors.rates(image.argb))
        }
    }

    companion object {
        private const val LATEST = "https://mesonet.agron.iastate.edu/data/gis/images/4326/USCOMP/n0q_0.json"
        private const val WMS = "https://mesonet.agron.iastate.edu/cgi-bin/wms/nexrad/n0q-t.cgi"
        private const val MAX_PIXELS = 640
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm':00Z'").withZone(ZoneOffset.UTC)

        fun url(time: Instant, b: GeoBounds, width: Int, height: Int): String {
            val box = listOf(b.lonMin, b.latMin, b.lonMax, b.latMax).joinToString(",") { String.format(Locale.ROOT, "%.4f", it) }
            return "$WMS?service=WMS&version=1.1.1&request=GetMap&layers=nexrad-n0q-wmst&styles=&srs=EPSG:4326" +
                "&bbox=$box&width=$width&height=$height&format=image/png&transparent=true&time=${TIME.format(time)}"
        }
    }
}

/**
 * IEM's N0Q colours, −5 to 75 dBZ in 0.5 dBZ steps (palette indices 55 … 215, dBZ = index / 2
 * − 32.5), from mesonet.agron.iastate.edu/GIS/rasters.php?rid=2. Rain rate from reflectivity by
 * Marshall–Palmer, Z = 200 R^1.6. Transparent pixels and colours not in the table (the greys
 * below −5 dBZ) are dry.
 */
object NexradColors {
    private val RGB = intArrayOf(
        0xADB3B4, 0xAAB0B4, 0xA4ABB4, 0xA0A8B4, 0x9DA5B4, 0x9AA2B4, 0x97A0B4, 0x949DB4,
        0x919AB4, 0x949BB5, 0x9098B4, 0x8C95B3, 0x8892B2, 0x808CB0, 0x7C89AF, 0x7886AE,
        0x7483AC, 0x7080AB, 0x6C7DAA, 0x6779A9, 0x6376A8, 0x5F73A7, 0x5B70A6, 0x576DA4,
        0x4F67A2, 0x4B64A1, 0x4761A0, 0x435E9F, 0x415B9E, 0x4361A2, 0x4568A6, 0x486FAA,
        0x4A76AE, 0x4D7DB2, 0x4F84B6, 0x518BBB, 0x5699C3, 0x599FC7, 0x5BA6CB, 0x5EADCF,
        0x60B4D4, 0x62BBD8, 0x65C2DC, 0x67C9E0, 0x6AD0E4, 0x6FD6E8, 0x68D6D7, 0x59D6B3,
        0x52D6A2, 0x4BD690, 0x43D67E, 0x3CD66D, 0x35D65B, 0x11D518, 0x11D117, 0x10CD17,
        0x10C816, 0x10C416, 0x0FBC15, 0x0FB714, 0x0EB314, 0x0EAF13, 0x0EAB13, 0x0DA612,
        0x0DA212, 0x0D9E11, 0x0C9911, 0x0C9510, 0x0C9110, 0x0B880F, 0x0B840E, 0x0A800E,
        0x0A7C0D, 0x0A770D, 0x09730C, 0x096F0C, 0x096B0B, 0x08660B, 0x08620A, 0x095E09,
        0x327308, 0x467D08, 0x5B8807, 0x6F9207, 0x849D06, 0x98A806, 0xADB205, 0xC1BD05,
        0xD6C704, 0xEAD204, 0xFFE200, 0xFFD800, 0xFFD300, 0xFFCE00, 0xFFC900, 0xFFC400,
        0xFFC000, 0xFFBB00, 0xFFB600, 0xFFB100, 0xFFAC00, 0xFFA700, 0xFFA200, 0xFF9900,
        0xFF9400, 0xFF8F00, 0xFF8A00, 0xFF8500, 0xFF8000, 0xFF0000, 0xF80000, 0xF10000,
        0xEA0000, 0xE30000, 0xD50000, 0xCD0000, 0xC60000, 0xBF0000, 0xB80000, 0xB10000,
        0xAA0000, 0xA30000, 0x9B0000, 0x940000, 0x8D0000, 0x7F0000, 0x780000, 0x710000,
        0xFFFFFF, 0xFFF5FF, 0xFFEAFF, 0xFFDFFF, 0xFFD4FF, 0xFFC9FF, 0xFFBEFF, 0xFFB3FF,
        0xFF9DFF, 0xFF92FF, 0xFF75FF, 0xFC6BFD, 0xF960FA, 0xF656F7, 0xF34BF4, 0xF040F1,
        0xED36EF, 0xEA2BEC, 0xE720E9, 0xE10BE3, 0xB200FF, 0xAC00FC, 0xA400F7, 0x9B00F4,
        0x9300EF, 0x8800EA, 0x8300E8, 0x7900E2, 0x7200DD, 0x6900DB, 0x05ECF0, 0x05EBF0,
        0x05EAF0,
    )

    private val rateOf: Map<Int, Float> = RGB.withIndex().associate { (i, rgb) -> rgb to rate(dbz(55 + i)) }

    fun dbz(index: Int) = index / 2.0 - 32.5

    /** Marshall–Palmer: mm/h from dBZ. */
    fun rate(dbz: Double): Float = (10.0.pow(dbz / 10) / 200).pow(1 / 1.6).toFloat()

    fun rates(argb: IntArray): FloatArray = FloatArray(argb.size) { i ->
        val p = argb[i]
        if (p ushr 24 == 0) 0f else rateOf[p and 0xFFFFFF] ?: 0f
    }

    val size: Int get() = RGB.size
}

internal fun floorTo(t: Instant, step: Long): Instant = Instant.ofEpochSecond(Math.floorDiv(t.epochSecond, step) * step)
