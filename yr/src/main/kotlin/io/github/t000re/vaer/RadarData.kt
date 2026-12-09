package io.github.t000re.vaer

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The radar map: 1080 × 720 px = 180 × 120 dither cells, ±90 min in 5-minute steps. */
object RadarMap {
    /** All the screen between the title (120 px) and the bottom bar (160 px): 1080 × 960. */
    const val WIDTH = 1080f
    const val HEIGHT = 960f
    val COLS = (WIDTH / Dither.CELL).toInt() // 180
    val ROWS = (HEIGHT / Dither.CELL).toInt() // 160

    const val STEP_MINUTES = 5
    const val STEPS_EACH_WAY = 18 // ±90 min

    /**
     * Rain density 0..1 for the dither from mm/h: six rain classes (0.1, 0.5, 1, 2, 5, 10 mm/h)
     * with the two lightest merged, giving five densities. With Bayer 4×4 that is 2, 5, 8, 12
     * and 16 dots of 16.
     */
    fun density(mmPerHour: Float): Float = when {
        mmPerHour.isNaN() || mmPerHour < 0.1f -> 0f
        mmPerHour < 1f -> 0.15f
        mmPerHour < 2f -> 0.3f
        mmPerHour < 5f -> 0.5f
        mmPerHour < 10f -> 0.75f
        else -> 1f
    }

    /**
     * Rain as one continuous intensity 0..1, which the frames carry: log scale, 0 below
     * 0.05 mm/h, 1 from 20 mm/h. The hi-fi map grades its dots by it; the ordinary map turns
     * it back into the five classes with [densityOfLevel].
     */
    fun level(mmPerHour: Float): Float {
        if (mmPerHour.isNaN() || mmPerHour <= MIN_RATE) return 0f
        return (kotlin.math.ln(mmPerHour / MIN_RATE) / kotlin.math.ln(MAX_RATE / MIN_RATE)).coerceIn(0f, 1f)
    }

    /** [density] for a [level]: the same five classes. */
    fun densityOfLevel(level: Float): Float = when {
        level < LEVEL_01 -> 0f
        level < LEVEL_1 -> 0.15f
        level < LEVEL_2 -> 0.3f
        level < LEVEL_5 -> 0.5f
        level < LEVEL_10 -> 0.75f
        else -> 1f
    }

    private const val MIN_RATE = 0.05f
    private const val MAX_RATE = 20f
    // Class edges as levels, a hair low so a rate exactly on an edge lands in the class above.
    private val LEVEL_01 = level(0.1f) - 1e-5f
    private val LEVEL_1 = level(1f) - 1e-5f
    private val LEVEL_2 = level(2f) - 1e-5f
    private val LEVEL_5 = level(5f) - 1e-5f
    private val LEVEL_10 = level(10f) - 1e-5f
}

/**
 * The area the radar map shows: about 100 × 67 km around a place, equirectangular, the same
 * scale everywhere (the longitude span widens with latitude). Build it with [around], which
 * snaps the centre to a ~5 km grid so small GPS moves don't refetch the radar.
 */
data class MapExtent(val centerLat: Double, val centerLon: Double) {
    val latMin = centerLat - LAT_SPAN / 2
    val latMax = centerLat + LAT_SPAN / 2
    private val lonSpan = LAT_SPAN * (RadarMap.WIDTH / RadarMap.HEIGHT) / cos(Math.toRadians(centerLat))
    val lonMin = centerLon - lonSpan / 2
    val lonMax = centerLon + lonSpan / 2

    fun x(lon: Double): Float = ((lon - lonMin) / lonSpan * RadarMap.WIDTH).toFloat()
    fun y(lat: Double): Float = ((latMax - lat) / LAT_SPAN * RadarMap.HEIGHT).toFloat()
    fun contains(lat: Double, lon: Double) = lat in latMin..latMax && lon in lonMin..lonMax

    /** Longitude at [fraction] (0..1) across the map, latitude at [fraction] down it. */
    fun lonAt(fraction: Double) = lonMin + fraction * lonSpan
    fun latAt(fraction: Double) = latMax - fraction * LAT_SPAN

    /** The radar grid rows and columns under the map, or null when the map is outside it. */
    val window: RadarWindow? = RadarWindow.covering(this)

    companion object {
        /** 0.8°, ≈ 89 km top to bottom: the same 0.6° per 720 px as the old 1080 × 720 map. */
        const val LAT_SPAN = 0.6 * RadarMap.HEIGHT / 720.0

        fun around(lat: Double, lon: Double) = MapExtent(
            centerLat = Math.round(lat / 0.05) * 0.05,
            centerLon = Math.round(lon / 0.1) * 0.1,
        )
    }
}

/** Grid columns [i0]…[i1] and rows [j0]…[j1] of the radar composite (inclusive). */
data class RadarWindow(val i0: Int, val i1: Int, val j0: Int, val j1: Int) {
    /** OPeNDAP `[rows][cols]`, brackets pre-encoded: THREDDS rejects raw ones. */
    val query: String get() = "%5B$j0:1:$j1%5D%5B$i0:1:$i1%5D"

    companion object {
        private const val MARGIN = 2 // grid cells (km)

        /** Projects the map's edges onto the grid; null if the map doesn't overlap it at all. */
        fun covering(extent: MapExtent): RadarWindow? {
            var xMin = Double.MAX_VALUE; var xMax = -Double.MAX_VALUE
            var yMin = Double.MAX_VALUE; var yMax = -Double.MAX_VALUE
            for (k in 0..8) {
                val f = k / 8.0
                for ((lat, lon) in listOf(
                    extent.latMin to extent.lonAt(f), extent.latMax to extent.lonAt(f),
                    extent.latAt(f) to extent.lonMin, extent.latAt(f) to extent.lonMax,
                )) {
                    val (x, y) = NordicLcc.forward(lat, lon)
                    xMin = minOf(xMin, x); xMax = maxOf(xMax, x)
                    yMin = minOf(yMin, y); yMax = maxOf(yMax, y)
                }
            }
            val i0 = floor((xMin - NordicLcc.X0) / NordicLcc.CELL).toInt() - MARGIN
            val i1 = ceil((xMax - NordicLcc.X0) / NordicLcc.CELL).toInt() + MARGIN
            val j0 = floor((NordicLcc.Y0 - yMax) / NordicLcc.CELL).toInt() - MARGIN
            val j1 = ceil((NordicLcc.Y0 - yMin) / NordicLcc.CELL).toInt() + MARGIN
            val window = RadarWindow(
                i0.coerceAtLeast(0), i1.coerceAtMost(NordicLcc.NX - 1),
                j0.coerceAtLeast(0), j1.coerceAtMost(NordicLcc.NY - 1),
            )
            // A sliver at the grid's edge isn't worth a map (and can't be interpolated).
            return window.takeIf { it.i1 - it.i0 >= 4 && it.j1 - it.j0 >= 4 }
        }
    }
}

/**
 * MET Norway's 1 km Nordic radar composite (Lambert conformal conic). Forward projection
 * from lon/lat to grid metres, per the datasets' `+proj=lcc +lat_0=63 +lon_0=15 +lat_1=63
 * +lat_2=63 +R=6371000`.
 */
object NordicLcc {
    private const val R = 6_371_000.0
    private val LAT0 = Math.toRadians(63.0)
    private val LON0 = Math.toRadians(15.0)
    private val N = sin(LAT0)
    private val F = cos(LAT0) * tan(PI / 4 + LAT0 / 2).pow(N) / N
    private val RHO0 = R * F / tan(PI / 4 + LAT0 / 2).pow(N)

    /** The grid: Xc = X0 + CELL · i (i < NX), Yc = Y0 − CELL · j (j < NY). */
    const val X0 = -796_000.0
    const val Y0 = 1_125_000.0
    const val CELL = 1_000.0
    const val NX = 1694
    const val NY = 2134

    /** (x, y) in metres. */
    fun forward(lat: Double, lon: Double): Pair<Double, Double> {
        val rho = R * F / tan(PI / 4 + Math.toRadians(lat) / 2).pow(N)
        val theta = N * (Math.toRadians(lon) - LON0)
        return rho * sin(theta) to RHO0 - rho * cos(theta)
    }
}

/** A stack of rain-rate grids as returned by OPeNDAP, plus its coordinate maps. */
class RadarGrid(
    val times: LongArray,
    val ny: Int,
    val nx: Int,
    val yc: FloatArray,
    val xc: FloatArray,
    /** [time][y][x], mm/h, NaN for no data. */
    val values: FloatArray,
) {
    /**
     * Resamples time step [t] onto the 180 × 120 map cells (bilinear), as [RadarMap.level]s.
     * Cells outside the grid get 0.
     */
    fun toMapLevels(t: Int, extent: MapExtent): FloatArray {
        val out = FloatArray(RadarMap.COLS * RadarMap.ROWS)
        val dx = xc[1] - xc[0]
        val dy = yc[1] - yc[0]
        val base = t * ny * nx
        for (row in 0 until RadarMap.ROWS) {
            val lat = extent.latAt((row + 0.5) / RadarMap.ROWS)
            for (col in 0 until RadarMap.COLS) {
                val lon = extent.lonAt((col + 0.5) / RadarMap.COLS)
                val (x, y) = NordicLcc.forward(lat, lon)
                val gx = ((x - xc[0]) / dx).toFloat()
                val gy = ((y - yc[0]) / dy).toFloat()
                out[row * RadarMap.COLS + col] = RadarMap.level(bilinear(base, gx, gy))
            }
        }
        return out
    }

    private fun bilinear(base: Int, gx: Float, gy: Float): Float {
        if (gx < 0f || gy < 0f || gx > nx - 1 || gy > ny - 1) return 0f
        val x0 = gx.toInt().coerceAtMost(nx - 2)
        val y0 = gy.toInt().coerceAtMost(ny - 2)
        val fx = gx - x0
        val fy = gy - y0
        fun v(x: Int, y: Int) = values[base + y * nx + x].let { if (it.isNaN()) 0f else it }
        val top = v(x0, y0) * (1 - fx) + v(x0 + 1, y0) * fx
        val bottom = v(x0, y0 + 1) * (1 - fx) + v(x0 + 1, y0 + 1) * fx
        return top * (1 - fy) + bottom * fy
    }

    companion object {
        /**
         * Parses an OPeNDAP `.ascii` response for a 3-D Grid called `lwe_precipitation_rate`
         * with maps `time`, `Yc`, `Xc`. Fill values (~9.97e36) become NaN.
         */
        fun parseAscii(body: String): RadarGrid {
            val lines = body.lineSequence().iterator()
            var nt = 0
            var ny = 0
            var nx = 0
            var values = FloatArray(0)
            var times = LongArray(0)
            var yc = FloatArray(0)
            var xc = FloatArray(0)
            val dims = Regex("""^lwe_precipitation_rate\.lwe_precipitation_rate\[(\d+)]\[(\d+)]\[(\d+)]""")
            val rowHead = Regex("""^\[(\d+)]\[(\d+)],""")
            while (lines.hasNext()) {
                val line = lines.next()
                dims.find(line)?.let { m ->
                    nt = m.groupValues[1].toInt(); ny = m.groupValues[2].toInt(); nx = m.groupValues[3].toInt()
                    values = FloatArray(nt * ny * nx) { Float.NaN }
                    return@let
                }
                val head = rowHead.find(line)
                if (head != null && values.isNotEmpty()) {
                    val t = head.groupValues[1].toInt()
                    val y = head.groupValues[2].toInt()
                    val numbers = line.substring(head.range.last + 1).split(',')
                    val base = (t * ny + y) * nx
                    for (x in 0 until minOf(nx, numbers.size)) {
                        val v = numbers[x].trim().toFloatOrNull() ?: Float.NaN
                        values[base + x] = if (v > 1e30f || v < 0f) Float.NaN else v
                    }
                    continue
                }
                when {
                    line.startsWith("lwe_precipitation_rate.time[") && lines.hasNext() ->
                        times = lines.next().numbers().map { it.toDouble().toLong() }.toLongArray()
                    line.startsWith("lwe_precipitation_rate.Yc[") && lines.hasNext() ->
                        yc = lines.next().numbers().map { it.toFloat() }.toFloatArray()
                    line.startsWith("lwe_precipitation_rate.Xc[") && lines.hasNext() ->
                        xc = lines.next().numbers().map { it.toFloat() }.toFloatArray()
                }
            }
            require(nt > 0 && times.size == nt && yc.size == ny && xc.size == nx) { "Unexpected OPeNDAP response" }
            return RadarGrid(times, ny, nx, yc, xc, values)
        }

        private fun String.numbers() = split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}

/**
 * Radar frames from thredds.met.no (MET Norway, CC BY 4.0): observations for the last 90
 * minutes and the latest nowcast run for the next 90. Fetched one request at a time, as
 * THREDDS asks, and only while the Radar screen is visible.
 */
class RadarApi(private val client: HttpClient = MetApi.defaultClient(connectTimeoutMillis = 4_000, socketTimeoutMillis = 6_000)) {

    /** The nowcast run at [run]: 19 steps, +0 … +90 min. Null if that run isn't published (yet). */
    suspend fun forecast(run: Instant, window: RadarWindow): RadarGrid? =
        fetch("$BASE/radarnowcasting/$FORECAST_PREFIX.${stamp(run)}.nc.ascii?lwe_precipitation_rate%5B0:1:18%5D${window.query}")

    /** The observed composite at [time]. Null if missing (MET has gaps: hours at a time when its composite is down). */
    suspend fun observed(time: Instant, window: RadarWindow): RadarGrid? =
        fetch("$BASE/remotesensing/reflectivity-nordic/latest/$OBSERVED_PREFIX.${stamp(time)}.nc.ascii?lwe_precipitation_rate%5B0%5D${window.query}")

    private suspend fun fetch(url: String): RadarGrid? {
        val response = client.get(url)
        if (response.status == HttpStatusCode.NotFound) return null
        check(response.status == HttpStatusCode.OK) { "THREDDS ${response.status.value}" }
        val body = response.bodyAsText()
        return withContext(Dispatchers.Default) { RadarGrid.parseAscii(body) }
    }

    companion object {
        private const val BASE = "https://thredds.met.no/thredds/dodsC"
        private const val FORECAST_PREFIX = "yrwms-nordic.mos.pcappi-0-rr.noclass-clfilter-novpr-clcorr-block.nordiclcc-1000"
        private const val OBSERVED_PREFIX = "yrwms-nordic.mos.pcappi-0-dbz.noclass-clfilter-novpr-clcorr-block.nordiclcc-1000"

        private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        fun stamp(time: Instant): String = STAMP.format(time)
    }
}

/** One step of the ±90 min timeline: [RadarMap.level] per map cell, null until loaded (or if missing). */
class RadarFrame(val time: Instant, val observed: Boolean, val levels: FloatArray?)

/** Where the map's radar comes from. */
enum class RadarSource { MET_NORDIC, OPERA, NEXRAD }

/** What the Radar screen wants a map of: the area, and whether MET has a nowcast for the place. */
data class RadarTarget(val extent: MapExtent, val metNowcast: Boolean) {
    /**
     * MET's Nordic composite and nowcast where MET covers the place; else OPERA inside its
     * grid (whether a radar actually reaches the place shows in the first scan); else NEXRAD
     * in the contiguous US; else nothing.
     */
    val source: RadarSource?
        get() = when {
            extent.window != null && metNowcast -> RadarSource.MET_NORDIC
            OperaGrid.contains(extent.centerLat, extent.centerLon) -> RadarSource.OPERA
            Conus.contains(extent.centerLat, extent.centerLon) -> RadarSource.NEXRAD
            else -> null
        }

    /** OPERA's grid reaches the place too, so it can stand in for MET. */
    val operaCovers: Boolean get() = OperaGrid.contains(extent.centerLat, extent.centerLon)
}

data class RadarState(
    /** The area [frames] cover; null until there is a place. */
    val extent: MapExtent? = null,
    val source: RadarSource? = null,
    /** False when no radar reaches the place. */
    val covered: Boolean = true,
    /** 37 frames, −90 … +90 min around [nowIndex]; empty before the first load. */
    val frames: List<RadarFrame> = emptyList(),
    val loading: Boolean = false,
    val failed: Boolean = false,
) {
    val nowIndex: Int get() = RadarMap.STEPS_EACH_WAY
}

/** Keeps the timeline for one map up to date. */
private interface RadarProvider {
    /** Fetches what is new, calling [publish] as frames arrive. False if the place turns out to have no radar. */
    suspend fun refresh(now: Instant, publish: (List<RadarFrame>) -> Unit): Boolean
}

/** In-memory radar cache shared by visits to the Radar screen, for one map at a time. */
object RadarRepository {
    private const val TAG = "Vaer"
    private val met by lazy { RadarApi() }
    private val opera by lazy { OperaApi() }
    private val iem by lazy { IemApi() }
    private val _state = MutableStateFlow(RadarState())
    val state: StateFlow<RadarState> = _state.asStateFlow()

    private var target: RadarTarget? = null
    private var provider: RadarProvider? = null

    /**
     * Keeps the timeline current for the latest of [targets] while collected. A new map area
     * or source drops the cache and starts over.
     */
    suspend fun refreshWhileVisible(targets: Flow<RadarTarget?>) {
        targets.distinctUntilChanged { a, b -> a?.extent == b?.extent && a?.source == b?.source }
            .collectLatest { follow(it) }
    }

    /** When thredds.met.no last failed to give a map anything; OPERA stands in for a while after. */
    private var metDownAt: Instant? = null

    private suspend fun follow(next: RadarTarget?) {
        val source = next?.source
        val metResting = metDownAt?.let { Instant.now().isBefore(it.plusSeconds(MET_REST_SECONDS)) } == true
        // OPERA stood in for MET and MET's rest is over: try MET again on this visit.
        val metRested = source == RadarSource.MET_NORDIC && provider != null && provider !is MetProvider && !metResting
        if (next?.extent != target?.extent || source != target?.source || provider == null || metRested) {
            target = next
            val actual = if (source == RadarSource.MET_NORDIC && metResting && next.operaCovers) RadarSource.OPERA else source
            // A source is only chosen for a target, so next is set whenever actual is.
            provider = next?.extent?.let { extent ->
                when (actual) {
                    RadarSource.MET_NORDIC -> MetProvider(extent, extent.window!!, met)
                    RadarSource.OPERA -> ObservedProvider(extent, opera)
                    RadarSource.NEXRAD -> ObservedProvider(extent, iem)
                    null -> null
                }
            }
            _state.value = RadarState(extent = next?.extent, source = actual, covered = next == null || actual != null)
        }
        var current = provider ?: return
        while (true) {
            val result = try {
                _state.update { it.copy(loading = true) }
                current.refresh(Instant.now()) { frames -> _state.update { it.copy(frames = frames) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "radar failed", e)
                null
            }
            if (result == false) {
                _state.update { it.copy(covered = false, loading = false, failed = false, frames = emptyList()) }
                return
            }
            // MET's radar server down (it times out rather than refusing) and nothing on the map
            // yet: OPERA covers the Nordics too, so switch to it rather than show nothing.
            if (result == null && current is MetProvider && _state.value.frames.isEmpty() && next?.operaCovers == true) {
                Log.w(TAG, "MET radar not answering; using OPERA")
                metDownAt = Instant.now()
                current = ObservedProvider(next.extent, opera)
                provider = current
                _state.update { it.copy(source = RadarSource.OPERA, failed = false) }
                continue
            }
            if (result == true && current is MetProvider) metDownAt = null
            // A radar back after an outage: "no coverage" from an earlier visit no longer holds.
            _state.update { it.copy(loading = false, failed = result == null, covered = it.covered || result == true) }
            delay(if (result == true) 2.minutes else 30.seconds)
        }
    }

    /** How long OPERA stands in after MET's radar server failed, before MET is tried again. */
    private const val MET_REST_SECONDS = 15 * 60L
}

/**
 * MET Norway's Nordic radar from thredds.met.no: observations for the last 90 minutes and the
 * latest nowcast run for the next 90, on the run's own 5-minute steps.
 */
private class MetProvider(
    private val extent: MapExtent,
    private val window: RadarWindow,
    private val api: RadarApi,
) : RadarProvider {
    private val observed = mutableMapOf<Long, FloatArray?>()
    private var forecastRun: Instant? = null
    private var forecast: List<FloatArray> = emptyList()

    override suspend fun refresh(now: Instant, publish: (List<RadarFrame>) -> Unit): Boolean {
        // Runs are published ~5 min after their nominal time.
        val newest = floorTo(now.minusSeconds(6 * 60), RadarMap.STEP_MINUTES * 60L)
        if (forecastRun == null || forecastRun!!.isBefore(newest)) {
            for (back in 0..3) {
                val run = newest.minusSeconds(back * 300L)
                if (run == forecastRun) break
                val grid = api.forecast(run, window) ?: continue
                forecast = withContext(Dispatchers.Default) { (0 until grid.times.size).map { grid.toMapLevels(it, extent) } }
                forecastRun = run
                publish(frames())
                break
            }
        }
        // No run among the last four: count it as MET's radar failing, so OPERA can stand in.
        val run = forecastRun ?: error("no MET radar run")
        // Observations: newest first, so the slider fills in from "now" backwards.
        for (k in 0..RadarMap.STEPS_EACH_WAY) {
            val time = run.minusSeconds(k * RadarMap.STEP_MINUTES * 60L)
            if (observed.containsKey(time.epochSecond)) continue
            val grid = api.observed(time, window)
            // A scan from the last quarter hour may not be out yet: ask again next time rather than keep the gap.
            if (grid == null && time.isAfter(now.minusSeconds(15 * 60))) continue
            observed[time.epochSecond] = grid?.let { withContext(Dispatchers.Default) { it.toMapLevels(0, extent) } }
            publish(frames())
        }
        observed.keys.retainAll { it >= run.epochSecond - RadarMap.STEPS_EACH_WAY * RadarMap.STEP_MINUTES * 60L }
        return true
    }

    private fun frames(): List<RadarFrame> {
        val run = forecastRun ?: return emptyList()
        return (-RadarMap.STEPS_EACH_WAY..RadarMap.STEPS_EACH_WAY).map { k ->
            val time = run.plusSeconds(k * RadarMap.STEP_MINUTES * 60L)
            if (k <= 0) {
                // "Now" prefers the observation and falls back to the run's +0 analysis.
                val obs = observed[time.epochSecond]
                RadarFrame(time, observed = true, levels = obs ?: if (k == 0) forecast.getOrNull(0) else null)
            } else {
                RadarFrame(time, observed = false, levels = forecast.getOrNull(k))
            }
        }
    }
}

/**
 * A timeline from observed scans only (OPERA, NEXRAD): no nowcast comes with them, so steps
 * between scans and after the latest one move the latest scan before them along the rain's
 * motion, estimated from the last two scans 15 minutes apart. The timeline is centred on the
 * current 5 minutes.
 */
private class ObservedProvider(private val extent: MapExtent, private val source: ScanSource) : RadarProvider {
    private val scans = HashMap<Long, RasterField>()
    private var latest: Instant? = null
    private var motion = Motion.STILL
    private var cache: Map<String, FloatArray> = emptyMap()

    override suspend fun refresh(now: Instant, publish: (List<RadarFrame>) -> Unit): Boolean {
        val step = RadarMap.STEP_MINUTES * 60L
        val base = floorTo(now, step)
        val times = (-RadarMap.STEPS_EACH_WAY..RadarMap.STEPS_EACH_WAY).map { base.plusSeconds(it * step) }
        suspend fun emit() {
            val (frames, used) = withContext(Dispatchers.Default) { ObservedTimeline.frames(times, scans, motion, extent, cache) }
            cache = used
            publish(frames)
        }

        val newest = source.latest(now) ?: error("no recent radar scan")
        if (newest != latest) {
            // Wide enough for 90 minutes of rain moving in from outside the map.
            val head = source.scan(newest, extent.bounds(HEAD_MARGIN_KM), HEAD_KM_PER_PIXEL) ?: error("radar scan missing")
            if (head.rate(extent.centerLat, extent.centerLon).isNaN()) return false
            scans[newest.epochSecond] = head
            latest = newest
            val olderTime = newest.minusSeconds(maxOf(source.cadence, MOTION_SECONDS))
            val older = scans[olderTime.epochSecond]?.takeIf { source.fixedGrid }
                ?: source.scan(olderTime, extent.bounds(MotionEstimate.OLDER_MARGIN_KM), MOTION_KM_PER_PIXEL)
            if (older != null) {
                if (source.fixedGrid) scans[olderTime.epochSecond] = older
                motion = withContext(Dispatchers.Default) { MotionEstimate.estimate(head, older, extent) }
            }
            emit()
        }
        val head = latest ?: return true
        // Earlier scans, newest first, so the slider fills in from "now" backwards. Steps between
        // OPERA's 15-minute scans are moved from the scan before, so those need a little margin.
        val margin = if (source.cadence > step) PAST_MARGIN_KM else 0.0
        var t = head.minusSeconds(source.cadence)
        while (t >= times.first().minusSeconds(source.cadence)) {
            if (!scans.containsKey(t.epochSecond)) {
                source.scan(t, extent.bounds(margin), DISPLAY_KM_PER_PIXEL)?.let { scans[t.epochSecond] = it }
                emit()
            }
            t = t.minusSeconds(source.cadence)
        }
        scans.keys.retainAll { it >= times.first().epochSecond - source.cadence }
        emit()
        return true
    }

    private companion object {
        const val HEAD_MARGIN_KM = 150.0
        const val PAST_MARGIN_KM = 25.0
        const val MOTION_SECONDS = 15 * 60L
        const val HEAD_KM_PER_PIXEL = 0.8
        const val MOTION_KM_PER_PIXEL = 1.5
        const val DISPLAY_KM_PER_PIXEL = 0.56 // one map cell
    }
}
