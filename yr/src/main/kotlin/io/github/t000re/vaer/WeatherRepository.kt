package io.github.t000re.vaer

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.sqrt
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

data class WeatherState(
    val snapshot: Snapshot = Snapshot(),
    /** True once the saved snapshot has been read from disk. */
    val restored: Boolean = false,
    /** A refresh is in flight. */
    val updating: Boolean = false,
    /** The last refresh attempt failed; what's shown is older data. */
    val offline: Boolean = false,
    val needsLocationPermission: Boolean = false,
)

/**
 * The single source of weather data for all three screens. Fetches only while a screen is
 * visible (see [refreshWhileVisible]); keeps the last data on disk so the tool opens
 * instantly and works offline.
 */
class WeatherRepository private constructor(
    private val dataStore: DataStore<Preferences>,
    private val api: MetApi = MetApi.shared,
) {
    private val _state = MutableStateFlow(WeatherState())
    val state: StateFlow<WeatherState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var lastLocationAttempt: Instant? = null
    private var permissionMissingSince: Instant? = null
    private var forecastValidation: Validation? = null
    private var nowcastValidation: Validation? = null
    private val observed by lazy { ObservedNowcast() }

    private class Validation(val lastModified: String?, val expires: Instant?)

    /** Wakes the refresh loop early, e.g. after the place changed. */
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** Runs until cancelled: refreshes whatever is due, then sleeps until the next thing is. */
    suspend fun refreshWhileVisible() {
        restore()
        while (true) {
            refreshDue()
            withTimeoutOrNull(nextCheckDelayMillis()) { wake.receive() }
        }
    }

    /** Outlives screens, so a choice made just before closing one is still saved. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Show weather for [place] instead of following GPS, and remember it in the recent list. */
    fun choose(place: Place) = scope.launch {
        restore()
        setSnapshot { s ->
            s.copy(
                chosenPlace = place,
                place = place,
                recent = (listOf(place) + s.recent.filterNot { it.sameAs(place) }).take(MAX_RECENT),
            )
        }
        save()
        wake.trySend(Unit)
    }

    /** Change a setting kept in the snapshot ([Snapshot.fahrenheit], [Snapshot.falling]). */
    fun setting(change: (Snapshot) -> Snapshot) = scope.launch {
        restore()
        setSnapshot(change)
        save()
    }

    /** Back to following GPS. */
    fun useCurrentLocation() = scope.launch {
        restore()
        lastLocationAttempt = null
        setSnapshot { it.copy(chosenPlace = null) }
        save()
        wake.trySend(Unit)
    }

    private suspend fun restore() {
        if (_state.value.restored) return
        val saved = dataStore.data.first()[SNAPSHOT]?.let {
            runCatching { MetApi.json.decodeFromString<Snapshot>(it) }.getOrNull()
        }
        _state.update { it.copy(snapshot = saved ?: Snapshot(), restored = true) }
    }

    private suspend fun refreshDue() = mutex.withLock {
        val now = Instant.now()
        val place = updatePlace(now) ?: return@withLock
        val snapshot = _state.value.snapshot
        val forecastDue = snapshot.forecast.isDue(now, FORECAST_MAX_AGE, forecastValidation) ||
            snapshot.forecastPlaceChanged(place) || snapshot.forecast.lacksWindDirection()
        val nowcastDue = snapshot.nowcast?.let {
            Instant.ofEpochSecond(it.fetchedAtEpochSeconds).plusSeconds(NOWCAST_MAX_AGE.inWholeSeconds)
                .isBefore(now) && nowcastValidation.expired(now)
        } ?: true || snapshot.nowcastPlaceChanged(place) || snapshot.nowcast.wantsObserved(place)
        if (!forecastDue && !nowcastDue) return@withLock

        _state.update { it.copy(updating = true) }
        var failed = false
        try {
            if (forecastDue) failed = !refreshForecast(place) || failed
            if (nowcastDue) failed = !refreshNowcast(place) || failed
        } finally {
            // Also when the screen closes mid-fetch, so "Updating…" doesn't linger.
            _state.update { it.copy(updating = false, offline = failed) }
        }
        save()
    }

    /** GPS at start of each visit (at most every 10 min); else the last place; else the dashboard default. */
    private suspend fun updatePlace(now: Instant): Place? {
        _state.value.snapshot.chosenPlace?.let { return it }
        val current = _state.value.snapshot.place
        val recentlyTried = lastLocationAttempt?.isAfter(now.minusSeconds(LOCATION_INTERVAL.inWholeSeconds)) == true
        if (current != null && recentlyTried) return current

        val permitted = DeviceLocation.hasPermission()
        _state.update { it.copy(needsLocationPermission = !permitted) }
        // Only a real GPS attempt counts: without permission, check again soon, so a "yes" to
        // the prompt (which reports nothing back) is picked up within seconds.
        if (permitted) {
            lastLocationAttempt = now
            permissionMissingSince = null
        } else if (permissionMissingSince == null) {
            permissionMissingSince = now
        }
        val fix = if (permitted) DeviceLocation.currentFix() else null
        val coordinates = fix
            ?: current?.let { return it }
            ?: DeviceLocation.dashboardDefault()
            ?: STAVANGER

        // Close to where we were: keep its name, unless that name came from a search.
        if (current != null && distanceKm(current, coordinates) < SAME_PLACE_KM && current.detail.isEmpty()) return current

        val name = try {
            api.placeName(coordinates.latitude, coordinates.longitude)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "place name failed", e)
            null
        }
        val place = Place(coordinates.latitude, coordinates.longitude, name ?: "Here")
        // The fix can take 20 s; a place picked meanwhile wins.
        setSnapshot { if (it.chosenPlace != null) it else it.copy(place = place) }
        return _state.value.snapshot.chosenPlace ?: place
    }

    private suspend fun refreshForecast(place: Place): Boolean = attempt("forecast") {
        val samePlace = !_state.value.snapshot.forecastPlaceChanged(place)
        // A forecast stored before 0.1.19 has no wind direction: fetch it whole, not "if modified".
        val since = forecastValidation?.lastModified?.takeIf { samePlace && !_state.value.snapshot.forecast.lacksWindDirection() }
        when (val result = api.locationforecast(place.latitude, place.longitude, since)) {
            is MetApi.Fetch.Fresh -> {
                // An empty forecast would leave Today on "Updating…" for good; count it as a failure.
                check(result.value.steps.isNotEmpty()) { "empty forecast" }
                forecastValidation = Validation(result.lastModified, result.expires)
                setSnapshot { it.copy(forecast = result.value, forecastPlace = place.coordinates()) }
            }
            is MetApi.Fetch.NotModified -> {
                forecastValidation = Validation(forecastValidation?.lastModified, result.expires)
                setSnapshot { s -> s.copy(forecast = s.forecast?.copy(fetchedAtEpochSeconds = Instant.now().epochSecond)) }
            }
        }
    }

    /**
     * MET's nowcast where it has one. Elsewhere, or while MET's radar is down, the nowcast
     * from OPERA or NEXRAD scans instead, if the place is inside one of those networks.
     */
    private suspend fun refreshNowcast(place: Place): Boolean = attempt("nowcast") {
        when (val result = api.nowcast(place.latitude, place.longitude, null)) {
            is MetApi.Fetch.Fresh -> {
                val met = result.value
                val observed = if (met.coverage == RadarCoverage.OK) null else observedNowcast(place, met)
                // An observed nowcast is redone when it's 5 minutes old, whatever MET's expiry says.
                nowcastValidation = if (observed != null) null else Validation(result.lastModified, result.expires)
                setSnapshot { it.copy(nowcast = observed ?: met, nowcastPlace = place.coordinates()) }
            }
            is MetApi.Fetch.NotModified -> nowcastValidation = Validation(null, result.expires)
        }
    }

    /** Null outside OPERA and NEXRAD. If their scans can't be read: "temporarily unavailable". */
    private suspend fun observedNowcast(place: Place, met: Nowcast): Nowcast? {
        val kind = observed.sourceFor(place.latitude, place.longitude) ?: return null
        return try {
            observed.nowcast(place.latitude, place.longitude, Instant.now())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "observed nowcast failed", e)
            met.copy(rates = emptyList(), coverage = RadarCoverage.TEMPORARILY_UNAVAILABLE, source = kind)
        }
    }

    private suspend fun attempt(what: String, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "$what failed", e)
        false
    }

    private fun nextCheckDelayMillis(): Long {
        val snapshot = _state.value.snapshot
        val now = Instant.now()
        val nowcastDue = snapshot.nowcast?.let { Instant.ofEpochSecond(it.fetchedAtEpochSeconds).plusSeconds(NOWCAST_MAX_AGE.inWholeSeconds) }
        val wait = nowcastDue?.let { it.toEpochMilli() - now.toEpochMilli() } ?: 0L
        val asking = permissionMissingSince?.let { now.isBefore(it.plusSeconds(PERMISSION_WATCH.inWholeSeconds)) } == true
        if (_state.value.needsLocationPermission && asking) return PERMISSION_POLL.inWholeMilliseconds
        val floor = if (_state.value.offline) RETRY_INTERVAL else MIN_CHECK_INTERVAL
        return wait.coerceIn(floor.inWholeMilliseconds, NOWCAST_MAX_AGE.inWholeMilliseconds)
    }

    private fun setSnapshot(transform: (Snapshot) -> Snapshot) =
        _state.update { it.copy(snapshot = transform(it.snapshot)) }

    private suspend fun save() {
        val encoded = MetApi.json.encodeToString(_state.value.snapshot)
        dataStore.edit { it[SNAPSHOT] = encoded }
    }

    private fun Forecast?.isDue(now: Instant, maxAge: kotlin.time.Duration, validation: Validation?): Boolean {
        if (this == null) return true
        val aged = Instant.ofEpochSecond(fetchedAtEpochSeconds).plusSeconds(maxAge.inWholeSeconds).isBefore(now)
        return aged && validation.expired(now)
    }

    /**
     * MET's "no coverage" saved by a version before observed nowcasts, for a place
     * OPERA or NEXRAD reaches: fetch again now rather than show nothing for five minutes.
     */
    private fun Nowcast?.wantsObserved(place: Place): Boolean =
        this != null && source == NowcastSource.MET && coverage == RadarCoverage.NOT_AVAILABLE &&
            observed.sourceFor(place.latitude, place.longitude) != null

    private fun Validation?.expired(now: Instant) = this?.expires?.isBefore(now) ?: true

    /** Stored by a version that didn't read the wind direction yet. */
    private fun Forecast?.lacksWindDirection(): Boolean =
        this != null && steps.any { it.windSpeed != null } && steps.none { it.windFrom != null }

    private fun Snapshot.forecastPlaceChanged(place: Place): Boolean =
        forecastPlace == null || distanceKm(place, forecastPlace) >= SAME_PLACE_KM

    private fun Snapshot.nowcastPlaceChanged(place: Place): Boolean =
        (nowcastPlace ?: forecastPlace).let { it == null || distanceKm(place, it) >= SAME_PLACE_KM }

    companion object {
        private const val TAG = "Vaer"
        private val SNAPSHOT = stringPreferencesKey("snapshot")
        private val FORECAST_MAX_AGE = 60.minutes
        private val NOWCAST_MAX_AGE = 5.minutes
        private val LOCATION_INTERVAL = 10.minutes
        private val MIN_CHECK_INTERVAL = 30.seconds
        private val RETRY_INTERVAL = 60.seconds
        /** While the location prompt may be open: how often, and for how long, to look for a "yes". */
        private val PERMISSION_POLL = 2.seconds
        private val PERMISSION_WATCH = 2.minutes
        private const val SAME_PLACE_KM = 2.0
        private const val MAX_RECENT = 8
        private val STAVANGER = Coordinates(58.9690, 5.7331)

        @Volatile private var instance: WeatherRepository? = null

        fun get(dataStore: DataStore<Preferences>): WeatherRepository =
            instance ?: synchronized(this) { instance ?: WeatherRepository(dataStore).also { instance = it } }

        fun distanceKm(a: Place, b: Coordinates) = distanceKm(a.coordinates(), b)

        /** Equirectangular approximation; plenty for "did we move a couple of km". */
        fun distanceKm(a: Coordinates, b: Coordinates): Double {
            val x = Math.toRadians(b.longitude - a.longitude) * cos(Math.toRadians((a.latitude + b.latitude) / 2))
            val y = Math.toRadians(b.latitude - a.latitude)
            return sqrt(x * x + y * y) * 6371.0
        }
    }
}

fun Place.coordinates() = Coordinates(latitude, longitude)

/** The place's own time zone, or the phone's when unknown (GPS places, old snapshots). */
fun Place?.zone(): ZoneId =
    this?.timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()

fun Place.sameAs(other: Place) =
    name == other.name && WeatherRepository.distanceKm(coordinates(), other.coordinates()) < 0.5
