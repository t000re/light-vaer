package io.github.t000re.vaer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.platform.LocalDensity
import com.thelightphone.sdk.ui.LightScrollView
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Hour by hour, opened by tapping a day on Week. It opens at that day; a finger scrolls on
 * through the following days.
 */
class HourlyViewModel(repository: WeatherRepository) : WeatherViewModel<Unit>(repository) {
    fun items(): List<HourItem> {
        val snapshot = weather.value.snapshot
        return snapshot.forecastHere?.let { WeatherMath.hours(it, now.value, zone, snapshot.fahrenheit) }.orEmpty()
    }
}

class HourlyScreen(
    sealedActivity: SealedLightActivity,
    private val startDate: LocalDate,
) : LightScreen<Unit, HourlyViewModel>(sealedActivity) {

    override val viewModelClass: Class<HourlyViewModel>
        get() = HourlyViewModel::class.java

    override fun createViewModel() = HourlyViewModel(WeatherRepository.get(lightContext.dataStore))

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.weather.collectAsState()
        val now by viewModel.now.collectAsState()
        val hour = now.epochSecond / 3600
        val items = remember(state.snapshot.forecastHere, state.snapshot.fahrenheit, state.snapshot.place, hour) { viewModel.items() }
        val scroll = rememberScrollState()
        val linePx = with(LocalDensity.current) { LINE_HEIGHT.dpx().toPx() }
        // Open at the chosen day's heading, once the list is there.
        var opened by remember { mutableStateOf(false) }
        LaunchedEffect(items.isNotEmpty()) {
            if (opened || items.isEmpty()) return@LaunchedEffect
            val start = items.indexOfFirst { it is DayHeader && it.date == startDate }.coerceAtLeast(0)
            withFrameMillis { } // let the list lay out, so the scroll range is known
            scroll.scrollTo((start * linePx).roundToInt())
            opened = true
        }
        // The title names the day of the top line, so it follows the scrolling.
        // Half a line of slack: the scroll position is whole px, the lines aren't.
        val top = ((scroll.value + linePx / 2) / linePx).toInt().coerceIn(0, maxOf(0, items.size - 1))
        val title = items.take(top + 1).lastOrNull { it is DayHeader }?.let { (it as DayHeader).label } ?: ""

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = { goBack() }, contentDescription = "Back"),
                    center = LightTopBarCenter.Text(title),
                )
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    LightScrollView(
                        modifier = Modifier.fillMaxSize().padding(start = 80.dpx(), end = 40.dpx()),
                        scrollState = scroll,
                    ) {
                        items.forEach { item ->
                            when (item) {
                                is DayHeader -> DayHeading(item.label)
                                is HourRow -> HourLine(item)
                            }
                        }
                        // Room to scroll the last day up to the top.
                        Spacer(Modifier.height((LINE_HEIGHT * 4).dpx()))
                    }
                    StatusLine(statusText(state, now, viewModel.zone) ?: if (items.isEmpty()) "Updating…" else null)
                }
            }
        }
    }
}

@Composable
private fun DayHeading(label: String) {
    Box(modifier = Modifier.fillMaxWidth().height(LINE_HEIGHT.dpx()), contentAlignment = Alignment.BottomStart) {
        LightText(
            text = label.uppercase(),
            variant = LightTextVariant.Detail,
            lighten = true,
            maxLines = 1,
            modifier = Modifier.padding(bottom = 16.dpx()),
        )
    }
}

/** Time, icon, rain, wind, temperature; the columns line up with Week's. */
@Composable
private fun HourLine(row: HourRow) {
    Row(
        modifier = Modifier.fillMaxWidth().height(LINE_HEIGHT.dpx()),
        horizontalArrangement = Arrangement.spacedBy(28.dpx()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LightText(text = row.label, variant = LightTextVariant.Copy, maxLines = 1, modifier = Modifier.weight(1f))
        Box(modifier = Modifier.size(WeekIcons.WIDTH.dpx(), WeekIcons.HEIGHT.dpx())) {
            row.illustration?.let { WeekIcon(it) }
        }
        LightText(
            text = if (row.precipitation < Format.MIN_PRECIPITATION) "" else Format.precipitation(row.precipitation),
            variant = LightTextVariant.Paragraph,
            lighten = true,
            align = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(180.dpx()),
        )
        Row(
            modifier = Modifier.width(130.dpx()),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(text = row.windSpeed?.toString() ?: "–", variant = LightTextVariant.Paragraph, lighten = true, maxLines = 1)
            Spacer(Modifier.width(10.dpx()))
            WindArrowIcon(row.windFrom.takeIf { (row.windSpeed ?: 0) > 0 }, Modifier.alpha(0.6f))
        }
        LightText(
            text = Format.temperature(row.temperature),
            variant = LightTextVariant.Copy,
            align = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.width(110.dpx()),
        )
    }
}

private const val LINE_HEIGHT = 104
