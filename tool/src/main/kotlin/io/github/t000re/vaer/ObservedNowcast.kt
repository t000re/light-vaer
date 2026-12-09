package io.github.t000re.vaer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Today's 90 minutes of rain where MET's nowcast doesn't reach: the latest OPERA (Europe) or
 * NEXRAD (contiguous US) scan, moved along the rain's motion as on the map, and read at the
 * place every 5 minutes. The same scans and motion as Map, but over a smaller area and at
 * 2 km detail, and only re-read when a new scan is out.
 */
class ObservedNowcast(
    private val opera: ScanSource = OperaApi(),
    private val nexrad: ScanSource = IemApi(),
) {
    private class Loaded(val source: ScanSource, val extent: MapExtent, val time: Instant, val head: RasterField, val motion: Motion)

    private var loaded: Loaded? = null

    /** OPERA inside its grid, else NEXRAD in the contiguous US, else none. */
    fun sourceFor(lat: Double, lon: Double): NowcastSource? = when {
        OperaGrid.contains(lat, lon) -> NowcastSource.OPERA
        Conus.contains(lat, lon) -> NowcastSource.NEXRAD
        else -> null
    }

    /**
     * The nowcast at ([lat], [lon]) from [now]: null outside both networks; coverage
     * NOT_AVAILABLE when the network's grid includes the place but no radar sees it. Throws
     * when the scans can't be fetched.
     */
    suspend fun nowcast(lat: Double, lon: Double, now: Instant): Nowcast? {
        val kind = sourceFor(lat, lon) ?: return null
        val source = if (kind == NowcastSource.OPERA) opera else nexrad
        val extent = MapExtent.around(lat, lon)
        val newest = source.latest(now) ?: error("no recent radar scan")
        val scans = loaded?.takeIf { it.source === source && it.extent == extent && it.time == newest }
            ?: load(source, extent, newest).also { loaded = it }
        val start = floorTo(now, WeatherMath.NOWCAST_STEP_SECONDS)
        if (scans.head.rate(lat, lon).isNaN()) {
            return Nowcast(start.epochSecond, emptyList(), RadarCoverage.NOT_AVAILABLE, now.epochSecond, kind)
        }
        val rates = withContext(Dispatchers.Default) {
            PointNowcast.rates(scans.head, scans.motion, lat, lon, start.epochSecond, WeatherMath.NOWCAST_POINTS)
        }
        return Nowcast(start.epochSecond, rates, RadarCoverage.OK, now.epochSecond, kind)
    }

    private suspend fun load(source: ScanSource, extent: MapExtent, newest: Instant): Loaded {
        val head = source.scan(newest, extent.bounds(HEAD_MARGIN_KM), KM_PER_PIXEL) ?: error("radar scan missing")
        val olderTime = newest.minusSeconds(maxOf(source.cadence, MOTION_SECONDS))
        val older = source.scan(olderTime, extent.bounds(MotionEstimate.OLDER_MARGIN_KM), KM_PER_PIXEL)
        val motion = older?.let { withContext(Dispatchers.Default) { MotionEstimate.estimate(head, it, extent) } } ?: Motion.STILL
        return Loaded(source, extent, newest, head, motion)
    }

    private companion object {
        /**
         * Rain reaching the place within 90 minutes, plus the scan's 15–30 minutes' delay, at up
         * to 120 km/h. The map uses the same margin around its own area.
         */
        const val HEAD_MARGIN_KM = 150.0
        const val KM_PER_PIXEL = 2.0 // OPERA's own pixels; NEXRAD is asked for the same
        const val MOTION_SECONDS = 15 * 60L
    }
}

/** Reading a moved scan at one point. Pure; see tests. */
object PointNowcast {
    /** Averaging radius at the scan's own time, and how much it widens per minute ahead. */
    private const val BASE_RADIUS_KM = 1.5
    private const val RADIUS_KM_PER_MINUTE = 0.08

    /**
     * mm/h at ([lat], [lon]) every 5 minutes from [startEpochSeconds], [points] in all: what
     * [scan] had upwind, moved by [motion] over the time since the scan. Each value averages
     * nine samples in a square that widens with lead time (1.5 km now, about 11 km two hours
     * on), because where a shower will be gets less certain the further ahead. Upwind spots
     * no radar sees count as dry.
     */
    fun rates(scan: RasterField, motion: Motion, lat: Double, lon: Double, startEpochSeconds: Long, points: Int): List<Double> =
        List(points) { k ->
            val t = startEpochSeconds + k * WeatherMath.NOWCAST_STEP_SECONDS
            val seconds = (t - scan.time.epochSecond).coerceAtLeast(0)
            val sourceLat = lat - motion.latPerSecond * seconds
            val sourceLon = lon - motion.lonPerSecond * seconds
            val radius = BASE_RADIUS_KM + RADIUS_KM_PER_MINUTE * seconds / 60.0
            val dLat = radius / KM_PER_DEGREE
            val dLon = radius / (KM_PER_DEGREE * kotlin.math.cos(Math.toRadians(lat)))
            var sum = 0.0
            for (i in -1..1) for (j in -1..1) {
                val r = scan.rate(sourceLat + j * dLat, sourceLon + i * dLon)
                if (!r.isNaN()) sum += r
            }
            sum / 9
        }
}
