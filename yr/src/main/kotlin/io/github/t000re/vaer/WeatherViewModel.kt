package io.github.t000re.vaer

import android.view.KeyEvent
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds

/**
 * Shared by the three screens: keeps data fresh and a clock ticking only while the screen
 * is visible, and stops everything when it's hidden or the app pauses.
 */
open class WeatherViewModel<R>(protected val repository: WeatherRepository) : LightViewModel<R>() {
    val weather: StateFlow<WeatherState> = repository.state

    private val _now = MutableStateFlow(Instant.now())
    val now: StateFlow<Instant> = _now.asStateFlow()

    /** The chosen place's time zone, so "today" and clock times are local there. */
    val zone: ZoneId get() = weather.value.snapshot.place.zone()

    fun toggleFahrenheit() = repository.setting { it.copy(fahrenheit = !it.fahrenheit) }

    fun toggleFalling() = repository.setting { it.copy(falling = !it.falling) }

    private var visibleJob: Job? = null

    override fun onScreenShow(screen: SimpleLightScreen<R>) {
        visibleJob?.cancel()
        visibleJob = viewModelScope.launch {
            launch { repository.refreshWhileVisible() }
            launch {
                while (isActive) {
                    _now.value = Instant.now()
                    delay(30.seconds)
                }
            }
            whileVisible()
        }
    }

    /**
     * One scroll-wheel click: +1 is down (later), -1 is up (earlier). Return true to use the
     * wheel on this screen; then LightOS doesn't get its key events and leaves the brightness
     * alone.
     */
    protected open fun onWheel(step: Int): Boolean = false

    /** Whether this screen uses the wheel, so its key-up and repeat events are kept from LightOS too. */
    protected open val usesWheel: Boolean = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = Wheel.step(keyCode) ?: return super.onKeyDown(keyCode, event)
        return onWheel(step) || super.onKeyDown(keyCode, event)
    }

    // The SDK forwards every key event a screen doesn't consume to LightOS, which turns the
    // brightness on the wheel's key-up. Consuming only key-down isn't enough.
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        (usesWheel && Wheel.step(keyCode) != null) || super.onKeyUp(keyCode, event)

    override fun onKeyMultiple(keyCode: Int, repeatCount: Int, event: KeyEvent): Boolean =
        (usesWheel && Wheel.step(keyCode) != null) || super.onKeyMultiple(keyCode, repeatCount, event)

    /** Extra work for as long as the screen is visible. */
    protected open suspend fun whileVisible() {}

    override fun onScreenHide(screen: SimpleLightScreen<R>) = stop()

    override fun onAppPause() = stop()

    private fun stop() {
        visibleJob?.cancel()
        visibleJob = null
    }
}

/** "Updating…" while a stale screen refreshes, "Updated 14:05" when offline, else nothing. */
fun statusText(state: WeatherState, now: Instant, zone: ZoneId): String? {
    val fetched = listOfNotNull(
        state.snapshot.forecastHere?.fetchedAtEpochSeconds,
        state.snapshot.nowcastHere?.fetchedAtEpochSeconds,
    ).maxOrNull()?.let(Instant::ofEpochSecond)
    return when {
        state.updating && isStale(state, now) -> "Updating…"
        state.offline && fetched != null -> "Updated " + clock(fetched, zone)
        state.offline -> "No connection"
        else -> null
    }
}

/** Data from an earlier visit, i.e. worth dimming while it refreshes. */
fun isStale(state: WeatherState, now: Instant): Boolean {
    val fetched = state.snapshot.forecastHere?.fetchedAtEpochSeconds ?: return true
    return now.epochSecond - fetched > 15 * 60
}

fun clock(instant: Instant, zone: ZoneId): String {
    val t = instant.atZone(zone)
    return "%02d:%02d".format(t.hour, t.minute)
}
