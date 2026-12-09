package io.github.t000re.vaer

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.abs
import kotlin.math.exp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RadarSourcesTest {
    private val stavanger = MapExtent.around(58.97, 5.73)
    private val t0 = Instant.parse("2026-12-08T12:00:00Z")

    @Test
    fun `each place gets the radar that covers it`() {
        fun source(lat: Double, lon: Double, met: Boolean = true) = RadarTarget(MapExtent.around(lat, lon), met).source
        assertEquals(RadarSource.MET_NORDIC, source(58.97, 5.73))
        // Where MET's nowcast says "not here", OPERA takes over.
        assertEquals(RadarSource.OPERA, source(58.97, 5.73, met = false))
        assertEquals(RadarSource.OPERA, source(51.5, -0.12, met = false)) // London
        assertEquals(RadarSource.OPERA, source(64.15, -21.94, met = false)) // Reykjavik
        assertEquals(RadarSource.OPERA, source(48.86, 2.35, met = false)) // Paris
        assertEquals(RadarSource.NEXRAD, source(41.88, -87.63, met = false)) // Chicago
        assertEquals(RadarSource.NEXRAD, source(32.35, -90.88, met = false)) // Vicksburg
        assertNull(source(35.68, 139.69, met = false)) // Tokyo
        assertNull(source(-33.87, 151.21, met = false)) // Sydney
    }

    @Test
    fun `OPERA's projection matches the reference`() {
        // From the spike's Python port of the EPSG LAEA formulas, checked against real scans.
        val expected = mapOf(
            (58.97 to 5.73) to (852.1891 to 825.2160),
            (51.5 to -0.12) to (624.8246 to 1219.6655),
            (64.15 to -21.94) to (227.7028 to 361.1618),
            (41.9 to 12.5) to (1079.3590 to 1775.0679),
            (55.0 to 10.0) to (975.0 to 1050.0),
        )
        for ((p, xy) in expected) {
            val (x, y) = OperaGrid.pixel(p.first, p.second)
            assertTrue(abs(x - xy.first) < 1e-3 && abs(y - xy.second) < 1e-3, "$p → $x, $y")
        }
        assertTrue(OperaGrid.contains(59.9, 10.7))
        assertTrue(!OperaGrid.contains(40.7, -74.0))
    }

    @Test
    fun `bounds add a margin in km`() {
        val b = stavanger.bounds(111.2)
        assertEquals(stavanger.latMin - 1.0, b.latMin, 1e-9)
        assertEquals(stavanger.latMax + 1.0, b.latMax, 1e-9)
        assertTrue(b.lonMax - stavanger.lonMax > 1.9) // 1° of longitude is ~57 km here
    }

    @Test
    fun `PNG decodes every filter type`() {
        val w = 7
        val h = 5
        val pixels = IntArray(w * h) { i -> (0xFF shl 24) or ((i * 37 and 0xFF) shl 16) or ((i * 11 and 0xFF) shl 8) or (255 - i) }
        pixels[3] = 0 // one transparent pixel
        val image = Png.decode(encodePng(w, h, pixels))
        assertEquals(w, image.width)
        assertEquals(h, image.height)
        assertEquals(pixels.toList(), image.argb.toList())
    }

    @Test
    fun `NEXRAD colours become rain rates`() {
        assertEquals(161, NexradColors.size)
        assertEquals(-5.0, NexradColors.dbz(55))
        assertEquals(75.0, NexradColors.dbz(215))
        // Marshall–Palmer: 20 dBZ ≈ 0.65 mm/h, 40 dBZ ≈ 11.5 mm/h.
        assertEquals(0.648f, NexradColors.rate(20.0), 0.01f)
        assertEquals(11.53f, NexradColors.rate(40.0), 0.05f)
        val first = 0xFF000000.toInt() or 0xADB3B4 // −5 dBZ
        val rates = NexradColors.rates(intArrayOf(0, first, 0xFFBDC1B4.toInt(), 0x00ADB3B4))
        assertEquals(0f, rates[0]) // transparent: dry
        assertEquals(NexradColors.rate(-5.0), rates[1])
        assertEquals(0f, rates[2]) // grey below −5 dBZ: dry
        assertEquals(0f, rates[3])
    }

    @Test
    fun `TIFF header gives the tile tables`() {
        val layout = TiffLayout.parse(tiffHeader())
        assertEquals(ByteOrder.LITTLE_ENDIAN, layout.order)
        assertEquals(1900, layout.width)
        assertEquals(2200, layout.height)
        assertEquals(512, layout.tileWidth)
        assertEquals(2, layout.samples)
        assertEquals(20, layout.offsets.size)
        assertEquals(1000L + 19 * 100, layout.offsets.last())
        assertEquals(50 + 19, layout.counts.last())
    }

    @Test
    fun `OPERA fields sample by projection and keep no-coverage apart from dry`() {
        val (x, y) = OperaGrid.pixel(stavanger.centerLat, stavanger.centerLon)
        val col0 = x.toInt() - 50
        val row0 = y.toInt() - 50
        val values = FloatArray(100 * 100) { 2f }
        for (r in 0 until 100) for (c in 0 until 50) values[r * 100 + c] = Float.NaN // west half: no radar
        val field = OperaField(t0, col0, row0, 100, 100, values)
        assertEquals(2f, field.rate(stavanger.centerLat, stavanger.centerLon + 0.3))
        assertTrue(field.rate(stavanger.centerLat, stavanger.centerLon - 0.5).isNaN())
        val d = field.levels(stavanger)
        assertEquals(RadarMap.level(2f), d[60 * RadarMap.COLS + 170], 1e-4f)
        assertEquals(0f, d[60 * RadarMap.COLS + 5])
    }

    @Test
    fun `motion is found from two scans`() {
        // A rain blob 30 km south-west of the centre moving 12 km east and 6 km north in 15 minutes.
        val older = blobField(t0, northKm = -15.0, eastKm = -30.0)
        val newer = blobField(t0.plusSeconds(900), northKm = -9.0, eastKm = -18.0)
        val m = MotionEstimate.estimate(newer, older, stavanger)
        val northKm = m.latPerSecond * 900 * KM_PER_DEGREE
        val eastKm = m.lonPerSecond * 900 * KM_PER_DEGREE * kotlin.math.cos(Math.toRadians(stavanger.centerLat))
        assertTrue(abs(northKm - 6) < 1.5 && abs(eastKm - 12) < 1.5, "moved $northKm km north, $eastKm km east")
        // Nothing to follow when it is dry.
        val dry = LatLonField(t0, stavanger.bounds(100.0), 50, 50, FloatArray(2500))
        assertEquals(Motion.STILL, MotionEstimate.estimate(dry, dry, stavanger))
    }

    @Test
    fun `the timeline shows scans at their time and moves the latest one forward`() {
        val a = blobField(t0, northKm = 0.0, eastKm = -20.0)
        val b = blobField(t0.plusSeconds(900), northKm = 0.0, eastKm = -10.0)
        val scans = mapOf(t0.epochSecond to a, b.time.epochSecond to b)
        val motion = Motion(0.0, (10 / (KM_PER_DEGREE * kotlin.math.cos(Math.toRadians(stavanger.centerLat)))) / 900)
        val times = (-2..6).map { t0.plusSeconds(it * 300L) }
        val (frames, cache) = ObservedTimeline.frames(times, scans, motion, stavanger, emptyMap())
        assertNull(frames[0].levels) // before the first scan
        assertNull(frames[1].levels)
        assertEquals(a.levels(stavanger).toList(), frames[2].levels!!.toList())
        assertEquals(b.levels(stavanger).toList(), frames[5].levels!!.toList())
        assertTrue(frames[5].observed && !frames[6].observed)
        // 15 minutes after the last scan the blob has moved another 10 km east: where a scan
        // 15 minutes later would have put it.
        val ahead = blobField(t0.plusSeconds(1800), northKm = 0.0, eastKm = 0.0).levels(stavanger)
        val moved = frames[8].levels!!
        val agree = moved.indices.count { (moved[it] > 0f) == (ahead[it] > 0f) } / moved.size.toFloat()
        assertTrue(agree > 0.98f, "agree $agree")
        // The cache keeps exactly what the frames used.
        assertEquals(7, cache.size)
    }

    /** A Gaussian rain blob (peak 8 mm/h, ~8 km wide) offset from the map's centre. */
    private fun blobField(time: Instant, northKm: Double, eastKm: Double): LatLonField {
        val bounds = stavanger.bounds(150.0)
        val w = 300
        val h = 300
        val cosLat = kotlin.math.cos(Math.toRadians(stavanger.centerLat))
        val values = FloatArray(w * h) { k ->
            val lon = bounds.lonMin + (k % w + 0.5) / w * (bounds.lonMax - bounds.lonMin)
            val lat = bounds.latMax - (k / w + 0.5) / h * (bounds.latMax - bounds.latMin)
            val dn = (lat - stavanger.centerLat) * KM_PER_DEGREE - northKm
            val de = (lon - stavanger.centerLon) * KM_PER_DEGREE * cosLat - eastKm
            (8 * exp(-(dn * dn + de * de) / (2 * 8.0 * 8.0))).toFloat()
        }
        return LatLonField(time, bounds, w, h, values)
    }

    private fun encodePng(w: Int, h: Int, argb: IntArray): ByteArray {
        val raw = ByteArrayOutputStream()
        val stride = w * 4
        var prev = ByteArray(stride)
        for (y in 0 until h) {
            val line = ByteArray(stride)
            for (x in 0 until w) {
                val p = argb[y * w + x]
                line[x * 4] = (p shr 16).toByte(); line[x * 4 + 1] = (p shr 8).toByte()
                line[x * 4 + 2] = p.toByte(); line[x * 4 + 3] = (p ushr 24).toByte()
            }
            val filter = y % 5
            raw.write(filter)
            for (i in 0 until stride) {
                val a = if (i >= 4) line[i - 4].toInt() and 0xFF else 0
                val b = prev[i].toInt() and 0xFF
                val c = if (i >= 4) prev[i - 4].toInt() and 0xFF else 0
                val predictor = when (filter) {
                    0 -> 0; 1 -> a; 2 -> b; 3 -> (a + b) / 2
                    else -> { val p = a + b - c; val pa = abs(p - a); val pb = abs(p - b); val pc = abs(p - c); if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c }
                }
                raw.write(((line[i].toInt() and 0xFF) - predictor) and 0xFF)
            }
            prev = line
        }
        val deflater = Deflater().apply { setInput(raw.toByteArray()); finish() }
        val compressed = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        while (!deflater.finished()) compressed.write(chunk, 0, deflater.deflate(chunk))
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        data.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        fun chunk(type: String, body: ByteArray) {
            data.writeInt(body.size)
            val t = type.toByteArray(Charsets.US_ASCII)
            data.write(t); data.write(body)
            data.writeInt(CRC32().apply { update(t); update(body) }.value.toInt())
        }
        chunk("IHDR", ByteBuffer.allocate(13).putInt(w).putInt(h).put(8).put(6).put(0).put(0).put(0).array())
        chunk("IDAT", compressed.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    /** A little-endian classic TIFF header shaped like OPERA's, tile tables after the IFD. */
    private fun tiffHeader(): ByteArray {
        val buf = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("II".toByteArray()).putShort(42).putInt(16)
        val tags = listOf(
            Triple(256, 3, 1900), Triple(257, 3, 2200), Triple(259, 3, 8), Triple(277, 3, 2), Triple(284, 3, 1),
            Triple(317, 3, 1), Triple(322, 3, 512), Triple(323, 3, 512),
        )
        val ifdEnd = 16 + 2 + (tags.size + 3) * 12 + 4
        buf.position(16)
        buf.putShort((tags.size + 3).toShort())
        for ((tag, type, value) in tags) buf.putShort(tag.toShort()).putShort(type.toShort()).putInt(1).putInt(value)
        buf.putShort(324).putShort(4).putInt(20).putInt(ifdEnd)
        buf.putShort(325).putShort(4).putInt(20).putInt(ifdEnd + 80)
        buf.putShort(339).putShort(3).putInt(2).putShort(3).putShort(3)
        buf.putInt(0)
        for (i in 0 until 20) buf.putInt(ifdEnd + i * 4, 1000 + i * 100)
        for (i in 0 until 20) buf.putInt(ifdEnd + 80 + i * 4, 50 + i)
        return buf.array()
    }
}
