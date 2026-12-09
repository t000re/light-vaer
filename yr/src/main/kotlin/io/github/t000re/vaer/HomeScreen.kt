package io.github.t000re.vaer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.InitialScreen
import com.thelightphone.sdk.SimpleLightScreen
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.lightClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput

class TodayViewModel(repository: WeatherRepository) : WeatherViewModel<Unit>(repository) {
    private val _scroll = MutableStateFlow(ChartScroll())
    val scroll: StateFlow<ChartScroll> = _scroll.asStateFlow()
    private var resetJob: Job? = null

    /** The wheel slides the rain chart ahead in time; 3 s without a click puts it back. */
    override val usesWheel = true

    /** Hi-fi scrolling (a setting, kept between launches). */
    private val fine: Boolean get() = weather.value.snapshot.fineScroll

    /** The scroll mode's name, shown for a moment after a double tap on the chart, then null. */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()
    private var noticeJob: Job? = null

    /** Double tap on the chart: classic or hi-fi scrolling. Back to now, so the steps line up. */
    fun toggleFineScroll() {
        val next = !fine
        repository.setting { it.copy(fineScroll = next) }
        resetJob?.cancel()
        _scroll.value = ChartScroll()
        noticeJob?.cancel()
        _notice.value = if (next) "Hi-fi" else "Classic"
        noticeJob = viewModelScope.launch {
            delay(NOTICE)
            _notice.value = null
        }
    }

    override fun onWheel(step: Int): Boolean {
        _scroll.value = _scroll.value.turn(step, fine)
        resetJob?.cancel()
        resetJob = viewModelScope.launch {
            delay(SCROLL_IDLE)
            _scroll.value = ChartScroll()
        }
        return true
    }

    override fun onScreenHide(screen: SimpleLightScreen<Unit>) {
        super.onScreenHide(screen)
        resetJob?.cancel()
        _scroll.value = ChartScroll()
    }

    companion object {
        val SCROLL_IDLE = 3.seconds
        val NOTICE = 1.5.seconds
    }
}

/** Today, the start screen. Week and Map are opened from here and report back where to go next. */
@InitialScreen
class HomeScreen(sealedActivity: SealedLightActivity) : LightScreen<Unit, TodayViewModel>(sealedActivity) {

    override val viewModelClass: Class<TodayViewModel>
        get() = TodayViewModel::class.java

    override fun createViewModel() = TodayViewModel(WeatherRepository.get(lightContext.dataStore))

    private fun open(destination: Destination) {
        when (destination) {
            Destination.TODAY -> Unit
            Destination.WEEK -> navigateTo(::WeekScreen) { open(it) }
            Destination.MAP -> navigateTo(::RadarScreen) { open(it) }
        }
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.weather.collectAsState()
        val now by viewModel.now.collectAsState()
        val scroll by viewModel.scroll.collectAsState()
        val notice by viewModel.notice.collectAsState()
        val permissionLauncher = rememberPermissionRequestLauncher(DeviceLocation.PERMISSION)
        var askedForPermission by remember { mutableStateOf(false) }

        LaunchedEffect(state.needsLocationPermission) {
            if (state.needsLocationPermission && !askedForPermission) {
                askedForPermission = true
                permissionLauncher?.launch()
            }
        }

        val nowcast = state.snapshot.nowcastHere
        // The chart starts at the 5-minute step covering now; the wheel moves the time shown.
        val start = remember(nowcast, now.epochSecond / 60) { WeatherMath.chartStart(nowcast, now) }
        val fine = state.snapshot.fineScroll
        val minutes = WeatherMath.scrollMinutes(start, viewModel.zone, scroll.steps, fine)

        LightTheme(colors = themeColors) {
            YrScaffold(
                title = state.snapshot.place?.name.orEmpty(),
                subtitle = if (minutes == 0) "Now" else clock(java.time.Instant.ofEpochSecond(start + minutes * 60L), viewModel.zone),
                current = Destination.TODAY,
                onNavigate = ::open,
                onTitleClick = { navigateTo(::PlaceScreen) },
            ) {
                TodayContent(
                    state, now, viewModel.zone, scroll, start, minutes,
                    onToggleFahrenheit = viewModel::toggleFahrenheit,
                    onToggleFalling = viewModel::toggleFalling,
                    onToggleFineScroll = viewModel::toggleFineScroll,
                    notice = notice,
                )
            }
        }
    }
}

@Composable
private fun TodayContent(
    state: WeatherState,
    now: java.time.Instant,
    zone: java.time.ZoneId,
    scroll: ChartScroll,
    start: Long,
    scrollMinutes: Int,
    onToggleFahrenheit: () -> Unit,
    onToggleFalling: () -> Unit,
    onToggleFineScroll: () -> Unit,
    notice: String?,
) {
    val forecast = state.snapshot.forecastHere
    // Recomputed each minute so the current hour follows the clock.
    val minute = now.epochSecond / 60
    val nowcast = state.snapshot.nowcastHere
    // The chart runs 12 h 90 min ahead of [start].
    val rates = remember(nowcast, forecast, start) { WeatherMath.chartStrip(nowcast, forecast, now) }
    // The numbers and the illustration are for the time the window starts at: now, or the time chosen.
    val fahrenheit = state.snapshot.fahrenheit
    val fine = state.snapshot.fineScroll
    val today = remember(forecast, nowcast, minute, scroll, fahrenheit, fine) {
        forecast?.let { WeatherMath.todayAt(it, nowcast, now, zone, scroll.steps, fahrenheit, fine) }
    }
    val status = statusText(state, now, zone)
    // What the illustration shows, so the label, the art and the falling weather agree.
    val snowing = today?.illustration == Illustration.SNOW
    val sleet = today?.illustration == Illustration.SLEET
    // A setting, kept between launches like °F.
    val falling = state.snapshot.falling
    val dimmed = state.updating && isStale(state, now)

    Box(modifier = Modifier.fillMaxSize()) {
        if (today != null) {
            Box(modifier = Modifier.fillMaxSize().alpha(if (dimmed) 0.5f else 1f)) {
                // 1. Temperature, y = 150
                LightText(
                    text = Format.temperature(today.temperature),
                    variant = LightTextVariant.Title,
                    maxLines = 1,
                    // Double-tap: °C ↔ °F, everywhere, and remembered.
                    modifier = Modifier
                        .offset(x = 80.dpx(), y = contentY(150))
                        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onToggleFahrenheit() }) },
                )

                // 2. Illustration, 360 × 264, right-aligned to the margin, y = 150
                today.illustration?.let { kind ->
                    // Tap: rain or snow falls faintly over the screen, one drop or flake per 0.1 mm.
                    WeatherIllustration(
                        kind = kind,
                        modifier = Modifier
                            .offset(x = 640.dpx(), y = contentY(150))
                            .lightClickable { onToggleFalling() },
                    )
                }

                // 3. Stat row, y = 430
                Row(
                    modifier = Modifier
                        .offset(y = contentY(430))
                        .padding(horizontal = 80.dpx())
                        .fillMaxWidth(),
                ) {
                    // Feels like sits under the temperature it qualifies; rain on the right.
                    Stat("FEELS LIKE", Format.temperature(today.feelsLike))
                    Spacer(Modifier.width(40.dpx()))
                    Stat("WIND", Format.wind(today.windSpeed)) {
                        // Where it blows to, as on Yr; none in calm air, where direction means little.
                        if ((today.windSpeed ?: 0) > 0) {
                            Spacer(Modifier.width(16.dpx()))
                            WindArrowIcon(today.windFrom)
                        }
                    }
                    Spacer(Modifier.width(40.dpx()))
                    Stat(
                        when {
                            snowing -> "SNOW"
                            sleet -> "SLEET"
                            else -> "RAIN"
                        },
                        Format.precipitation(today.rain),
                    )
                }

                // 4. Next 90 minutes; the chart's top is y = 686, baseline y = 956
                NowcastChart(
                    rates = rates,
                    startEpochSeconds = start,
                    zone = zone,
                    scrollMinutes = scrollMinutes,
                    fine = fine,
                    onDoubleTap = onToggleFineScroll,
                    message = WeatherMath.chartMessage(nowcast, state.updating),
                    modifier = Modifier.offset(x = 80.dpx(), y = contentY(686)),
                )
            }
        } else if (!state.updating && state.offline) {
            LightText(
                text = "No connection",
                variant = LightTextVariant.Copy,
                align = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center),
            )
        }

        if (falling && today != null) FallingWeather(
            snow = snowing,
            count = Fall.count(today.rain),
            windSpeed = today.windSpeed?.toDouble() ?: 0.0,
            windFrom = today.windFrom,
        )

        StatusLine(notice ?: status ?: if (today == null) "Updating…" else null)
    }
}

@Composable
private fun Stat(label: String, value: String, after: @Composable RowScope.() -> Unit = {}) {
    Column(modifier = Modifier.width(280.dpx())) {
        LightText(text = label, variant = LightTextVariant.Detail, lighten = true, maxLines = 1)
        Spacer(Modifier.height(6.dpx()))
        Row(verticalAlignment = Alignment.CenterVertically) {
            LightText(text = value, variant = LightTextVariant.Copy, maxLines = 1)
            after()
        }
    }
}

/** Superfine, secondary, centred just above the bottom bar (y ≈ 1030). */
@Composable
fun StatusLine(text: String?, modifier: Modifier = Modifier.offset(y = contentY(1026))) {
    if (text == null) return
    LightText(
        text = text,
        variant = LightTextVariant.Superfine,
        lighten = true,
        align = TextAlign.Center,
        maxLines = 1,
        modifier = modifier.fillMaxWidth(),
    )
}
