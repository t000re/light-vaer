package io.github.t000re.vaer

import java.time.Instant
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.sin
import kotlin.math.sqrt

/** A lat/lon box. */
data class GeoBounds(val latMin: Double, val latMax: Double, val lonMin: Double, val lonMax: Double) {
    fun contains(lat: Double, lon: Double) = lat in latMin..latMax && lon in lonMin..lonMax

    /** Points along the four edges, for projecting the box onto another grid. */
    fun edgePoints(steps: Int = 8): List<Pair<Double, Double>> = (0..steps).flatMap { k ->
        val f = k.toDouble() / steps
        val lat = latMin + f * (latMax - latMin)
        val lon = lonMin + f * (lonMax - lonMin)
        listOf(latMin to lon, latMax to lon, lat to lonMin, lat to lonMax)
    }
}

/** The map's area plus [km] on every side. */
fun MapExtent.bounds(km: Double = 0.0): GeoBounds {
    val dLat = km / KM_PER_DEGREE
    val dLon = km / (KM_PER_DEGREE * cos(Math.toRadians(centerLat)))
    return GeoBounds(latMin - dLat, latMax + dLat, lonMin - dLon, lonMax + dLon)
}

const val KM_PER_DEGREE = 111.2

/** How the rain moves, in degrees per second (north and east positive). */
data class Motion(val latPerSecond: Double, val lonPerSecond: Double) {
    companion object {
        val STILL = Motion(0.0, 0.0)
    }
}

/**
 * One observed radar scan as a raster of rain rates. [values] is mm/h per pixel, row by row:
 * 0 where the radar saw nothing (dry), NaN where no radar looks (outside coverage).
 */
abstract class RasterField(val time: Instant, val width: Int, val height: Int, val values: FloatArray) {
    /** Fractional pixel position of ([lat], [lon]); pixel centres are at whole numbers. */
    abstract fun pixel(lat: Double, lon: Double): Pair<Double, Double>

    /** Rain rate at a point, bilinear over the pixels that have coverage; NaN without any. */
    fun rate(lat: Double, lon: Double): Float {
        val (x, y) = pixel(lat, lon)
        return rateAt(x, y)
    }

    private fun rateAt(x: Double, y: Double): Float {
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val fx = (x - x0).toFloat()
        val fy = (y - y0).toFloat()
        var sum = 0f
        var weight = 0f
        fun add(px: Int, py: Int, w: Float) {
            if (w <= 0f || px < 0 || py < 0 || px >= width || py >= height) return
            val v = values[py * width + px]
            if (v.isNaN()) return
            sum += v * w
            weight += w
        }
        add(x0, y0, (1 - fx) * (1 - fy))
        add(x0 + 1, y0, fx * (1 - fy))
        add(x0, y0 + 1, (1 - fx) * fy)
        add(x0 + 1, y0 + 1, fx * fy)
        return if (weight > 0f) sum / weight else Float.NaN
    }

    /**
     * [RadarMap.level]s for the map cells, with the rain moved by [motion] over [seconds]: each cell
     * shows what was upwind. Pixel positions are projected on a coarse lattice and interpolated
     * between, which is exact enough over 100 km and keeps this cheap.
     */
    fun levels(extent: MapExtent, motion: Motion = Motion.STILL, seconds: Long = 0): FloatArray {
        val cols = RadarMap.COLS
        val rows = RadarMap.ROWS
        val dLat = motion.latPerSecond * seconds
        val dLon = motion.lonPerSecond * seconds
        val lx = cols / LATTICE + 1
        val ly = rows / LATTICE + 1
        val px = DoubleArray(lx * ly)
        val py = DoubleArray(lx * ly)
        for (j in 0 until ly) for (i in 0 until lx) {
            val lat = extent.latAt((j * LATTICE + 0.5) / rows) - dLat
            val lon = extent.lonAt((i * LATTICE + 0.5) / cols) - dLon
            val (x, y) = pixel(lat, lon)
            px[j * lx + i] = x
            py[j * lx + i] = y
        }
        val out = FloatArray(cols * rows)
        for (row in 0 until rows) {
            val j = (row / LATTICE).coerceAtMost(ly - 2)
            val fy = (row - j * LATTICE) / LATTICE.toDouble()
            for (col in 0 until cols) {
                val i = (col / LATTICE).coerceAtMost(lx - 2)
                val fx = (col - i * LATTICE) / LATTICE.toDouble()
                val a = j * lx + i
                val b = a + lx
                val x = (px[a] * (1 - fx) + px[a + 1] * fx) * (1 - fy) + (px[b] * (1 - fx) + px[b + 1] * fx) * fy
                val y = (py[a] * (1 - fx) + py[a + 1] * fx) * (1 - fy) + (py[b] * (1 - fx) + py[b + 1] * fx) * fy
                out[row * cols + col] = RadarMap.level(rateAt(x, y))
            }
        }
        return out
    }

    private companion object {
        const val LATTICE = 12 // cells; 180 × 120 → 16 × 11 projected points
    }
}

/** A raster on a plain lat/lon grid, as a WMS returns for EPSG:4326 (the Iowa NEXRAD frames). */
class LatLonField(time: Instant, val bounds: GeoBounds, width: Int, height: Int, values: FloatArray) :
    RasterField(time, width, height, values) {
    override fun pixel(lat: Double, lon: Double) =
        ((lon - bounds.lonMin) / (bounds.lonMax - bounds.lonMin) * width - 0.5) to
            ((bounds.latMax - lat) / (bounds.latMax - bounds.latMin) * height - 0.5)
}

/** A crop of the OPERA composite: pixels [col0] … and [row0] … of the 2 km LAEA grid. */
class OperaField(time: Instant, val col0: Int, val row0: Int, width: Int, height: Int, values: FloatArray) :
    RasterField(time, width, height, values) {
    override fun pixel(lat: Double, lon: Double): Pair<Double, Double> {
        val (x, y) = OperaGrid.pixel(lat, lon)
        return (x - 0.5 - col0) to (y - 0.5 - row0)
    }
}

/**
 * The OPERA pan-European composite grid: 1900 × 2200 pixels of 2 km in an ellipsoidal Lambert
 * azimuthal equal-area projection on WGS84 (lat 55°, lon 10°, false easting 1 950 000,
 * false northing −2 100 000), so the grid's top-left corner is (0, 0).
 */
object OperaGrid {
    const val WIDTH = 1900
    const val HEIGHT = 2200
    private const val PIXEL = 2000.0
    private const val A = 6_378_137.0
    private const val F = 1 / 298.257223563
    private const val E2 = F * (2 - F)
    private val E = sqrt(E2)
    private val LAT0 = Math.toRadians(55.0)
    private val LON0 = Math.toRadians(10.0)
    private const val FALSE_EASTING = 1_950_000.0
    private const val FALSE_NORTHING = -2_100_000.0

    private fun q(phi: Double): Double {
        val s = sin(phi)
        return (1 - E2) * (s / (1 - E2 * s * s) - (1 / (2 * E)) * ln((1 - E * s) / (1 + E * s)))
    }

    private val QP = q(Math.PI / 2)
    private val RQ = A * sqrt(QP / 2)
    private val B1 = asin(q(LAT0) / QP)
    private val D = A * (cos(LAT0) / sqrt(1 - E2 * sin(LAT0) * sin(LAT0))) / (RQ * cos(B1))

    /** Fractional (column, row) of ([lat], [lon]); the top-left corner of the grid is (0, 0). */
    fun pixel(lat: Double, lon: Double): Pair<Double, Double> {
        val beta = asin(q(Math.toRadians(lat)) / QP)
        val dl = Math.toRadians(lon) - LON0
        val b = RQ * sqrt(2 / (1 + sin(B1) * sin(beta) + cos(B1) * cos(beta) * cos(dl)))
        val x = b * D * cos(beta) * sin(dl) + FALSE_EASTING
        val y = (b / D) * (cos(B1) * sin(beta) - sin(B1) * cos(beta) * cos(dl)) + FALSE_NORTHING
        return x / PIXEL to -y / PIXEL
    }

    /** Is the point inside the grid at all (coverage inside it is a separate question)? */
    fun contains(lat: Double, lon: Double): Boolean {
        val (x, y) = pixel(lat, lon)
        return x in 0.0..WIDTH.toDouble() && y in 0.0..HEIGHT.toDouble()
    }
}

/**
 * Where the Iowa Environmental Mesonet NEXRAD composite reaches: the contiguous US and its
 * near neighbours (Toronto, Vancouver, Montréal), within [RANGE_KM] of a radar. The composite
 * itself can't tell "no rain" from "no radar" (both are transparent), so this decides.
 */
object Conus {
    val BOUNDS = GeoBounds(24.0, 50.0, -125.0, -66.0)
    private const val RANGE_KM = 250.0

    /** The 144 NEXRAD sites in [BOUNDS], latitude and longitude in pairs (IEM's NEXRAD network). */
    private val SITES = doubleArrayOf(
        45.46, -98.41, 35.15, -106.82, 36.98, -77.01, 35.23, -101.71, 25.61, -80.41, 44.91, -84.72,
        43.82, -91.19, 48.20, -122.50, 39.50, -121.63, 42.20, -75.98, 40.50, -124.29, 46.77, -100.76,
        45.85, -108.61, 33.17, -86.77, 41.96, -71.14, 25.92, -97.42, 42.95, -78.74, 24.60, -81.70,
        33.95, -81.12, 46.04, -67.81, 43.49, -116.24, 40.92, -78.00, 41.41, -81.86, 32.66, -81.04,
        27.78, -97.51, 44.51, -73.17, 41.15, -104.81, 38.50, -121.68, 37.76, -99.97, 29.27, -100.28,
        32.28, -89.98, 39.95, -74.41, 46.84, -92.21, 41.73, -93.72, 38.83, -75.44, 42.70, -83.47,
        41.61, -90.58, 32.54, -99.25, 38.81, -94.26, 31.89, -110.63, 42.59, -74.06, 31.46, -85.46,
        31.87, -106.70, 35.70, -114.89, 30.57, -85.92, 29.70, -98.03, 35.10, -117.56, 37.02, -80.27,
        34.36, -98.98, 34.63, -103.62, 33.36, -84.57, 43.59, -96.73, 34.57, -111.20, 39.79, -104.55,
        32.57, -97.30, 48.21, -106.62, 39.06, -108.21, 39.37, -101.70, 44.50, -88.11, 30.72, -97.38,
        42.89, -85.55, 34.88, -82.22, 33.90, -88.33, 43.89, -70.26, 30.52, -90.41, 33.08, -106.12,
        29.47, -95.08, 36.31, -119.63, 36.74, -87.28, 34.93, -86.08, 37.65, -97.44, 37.59, -112.86,
        39.42, -83.82, 40.15, -89.34, 39.71, -86.28, 36.17, -95.56, 33.29, -111.67, 41.36, -85.70,
        30.48, -81.70, 32.67, -83.35, 37.59, -83.31, 33.65, -101.81, 30.12, -93.22, 47.12, -124.11,
        30.34, -89.83, 41.96, -100.58, 41.60, -88.08, 40.74, -116.80, 38.70, -90.68, 33.99, -78.43,
        37.98, -85.94, 38.98, -77.49, 34.84, -92.26, 31.94, -102.19, 42.08, -122.72, 48.39, -100.86,
        34.78, -76.88, 42.97, -88.55, 28.11, -80.65, 30.68, -88.24, 44.85, -93.56, 46.53, -87.55,
        36.17, -83.40, 47.04, -113.99, 41.26, -112.45, 37.16, -121.90, 47.53, -97.33, 32.54, -85.79,
        32.92, -117.04, 35.34, -89.87, 41.32, -96.37, 36.25, -86.56, 40.87, -72.86, 47.68, -117.63,
        37.07, -88.77, 40.53, -80.22, 45.69, -118.85, 31.16, -92.98, 38.46, -104.18, 35.66, -78.49,
        39.75, -119.46, 43.07, -108.48, 38.31, -81.72, 45.72, -122.97, 43.11, -112.69, 37.23, -93.40,
        32.45, -93.84, 31.37, -100.49, 33.82, -117.64, 35.29, -94.36, 27.70, -82.40, 47.46, -111.39,
        30.40, -84.33, 35.33, -97.28, 39.00, -96.23, 43.76, -75.68, 44.12, -102.83, 40.32, -98.44,
        30.89, -83.00, 34.84, -120.40, 36.74, -98.13, 34.41, -119.18, 38.26, -87.72, 32.49, -114.66,
    )

    fun contains(lat: Double, lon: Double): Boolean {
        if (!BOUNDS.contains(lat, lon)) return false
        for (i in SITES.indices step 2) {
            val dLat = Math.toRadians(SITES[i] - lat)
            val dLon = Math.toRadians(SITES[i + 1] - lon) * cos(Math.toRadians((SITES[i] + lat) / 2))
            if (sqrt(dLat * dLat + dLon * dLon) * 6371.0 <= RANGE_KM) return true
        }
        return false
    }
}

/**
 * Motion from two scans: the shift that best lines up the older scan with the newer, found by
 * trying every shift on a coarse grid over twice the map's area (block matching on log rain
 * rate). Too little rain to match gives [Motion.STILL].
 */
object MotionEstimate {
    private const val NX = 100 // ≈ 2 km cells over twice the map's width
    private const val NY = 67
    private const val SEARCH = 15 // cells each way: 30 km, 120 km/h over 15 minutes
    private const val MIN_RAIN_SHARE = 0.01

    /** Margin, in km, the older scan needs around the map for every shift to be compared. */
    const val OLDER_MARGIN_KM = 90.0

    fun estimate(newer: RasterField, older: RasterField, extent: MapExtent): Motion {
        val seconds = newer.time.epochSecond - older.time.epochSecond
        if (seconds <= 0) return Motion.STILL
        val latSpan = extent.latMax - extent.latMin
        val lonSpan = extent.lonMax - extent.lonMin
        val cellLat = 2 * latSpan / NY
        val cellLon = 2 * lonSpan / NX
        val lat0 = extent.centerLat + latSpan // top edge of the coarse grid
        val lon0 = extent.centerLon - lonSpan // left edge

        fun sample(field: RasterField, nx: Int, ny: Int, pad: Int): FloatArray = FloatArray(nx * ny) { k ->
            val i = k % nx - pad
            val j = k / nx - pad
            val r = field.rate(lat0 - (j + 0.5) * cellLat, lon0 + (i + 0.5) * cellLon)
            if (r.isNaN()) Float.NaN else ln1p(r.coerceAtLeast(0f))
        }

        val a = sample(newer, NX, NY, 0)
        val wide = NX + 2 * SEARCH
        val b = sample(older, wide, NY + 2 * SEARCH, SEARCH)
        val wet = ln1p(0.1f)
        val minWet = (MIN_RAIN_SHARE * NX * NY).toInt()
        if (a.count { it >= wet } < minWet || b.count { it >= wet } < minWet) return Motion.STILL

        // cost[sy][sx]: mean absolute difference between newer(p) and older(p − shift).
        val n = 2 * SEARCH + 1
        val cost = DoubleArray(n * n) { Double.MAX_VALUE }
        for (sy in -SEARCH..SEARCH) for (sx in -SEARCH..SEARCH) {
            var sum = 0.0
            var count = 0
            for (j in 0 until NY) {
                val bRow = (j - sy + SEARCH) * wide + SEARCH - sx
                val aRow = j * NX
                for (i in 0 until NX) {
                    val va = a[aRow + i]
                    val vb = b[bRow + i]
                    if (va.isNaN() || vb.isNaN()) continue
                    sum += abs(va - vb)
                    count++
                }
            }
            if (count > NX * NY / 2) cost[(sy + SEARCH) * n + sx + SEARCH] = sum / count
        }
        // The best shift; ties go to the smallest one, so still air wins over a guess.
        var best = SEARCH * n + SEARCH
        for (k in cost.indices) {
            val d = sq(k % n - SEARCH) + sq(k / n - SEARCH)
            val dBest = sq(best % n - SEARCH) + sq(best / n - SEARCH)
            if (cost[k] < cost[best] - 1e-9 || (abs(cost[k] - cost[best]) <= 1e-9 && d < dBest)) best = k
        }
        if (cost[best] == Double.MAX_VALUE) return Motion.STILL
        val bx = best % n
        val by = best / n
        val sx = bx - SEARCH + refine(cost, n, bx, by, 1, 0)
        val sy = by - SEARCH + refine(cost, n, bx, by, 0, 1)
        // A shift of sx cells east and sy cells south.
        return Motion(latPerSecond = -sy * cellLat / seconds, lonPerSecond = sx * cellLon / seconds)
    }

    /** Sub-cell offset from a parabola through the best cost and its two neighbours. */
    private fun refine(cost: DoubleArray, n: Int, x: Int, y: Int, dx: Int, dy: Int): Double {
        val x1 = x - dx; val y1 = y - dy; val x2 = x + dx; val y2 = y + dy
        if (x1 < 0 || y1 < 0 || x2 >= n || y2 >= n) return 0.0
        val c0 = cost[y * n + x]
        val cm = cost[y1 * n + x1]
        val cp = cost[y2 * n + x2]
        if (cm == Double.MAX_VALUE || cp == Double.MAX_VALUE) return 0.0
        val denominator = cm - 2 * c0 + cp
        return if (denominator <= 1e-12) 0.0 else ((cm - cp) / (2 * denominator)).coerceIn(-0.5, 0.5)
    }

    private fun sq(v: Int) = v * v
}

/**
 * The ±90 min timeline from observed scans: a step with a scan at exactly its time shows it;
 * any other step shows the latest scan before it, moved along by [motion]. Steps before the
 * first scan stay empty.
 */
object ObservedTimeline {
    /** The frames, and the cache entries they used (to pass in next time). */
    fun frames(
        times: List<Instant>,
        scans: Map<Long, RasterField>,
        motion: Motion,
        extent: MapExtent,
        cache: Map<String, FloatArray>,
    ): Pair<List<RadarFrame>, Map<String, FloatArray>> {
        val latest = scans.keys.maxOrNull()
        val used = HashMap<String, FloatArray>()
        val frames = times.map { time ->
            val t = time.epochSecond
            val source = scans.keys.filter { it <= t }.maxOrNull()?.let { scans[it] }
            val observed = latest != null && t <= latest
            if (source == null) return@map RadarFrame(time, observed, null)
            val seconds = t - source.time.epochSecond
            val key = if (seconds == 0L) "$t" else "${source.time.epochSecond}+$seconds@$motion"
            val levels = used[key] ?: cache[key] ?: source.levels(extent, motion, seconds)
            used[key] = levels
            RadarFrame(time, observed, levels)
        }
        return frames to used
    }
}
