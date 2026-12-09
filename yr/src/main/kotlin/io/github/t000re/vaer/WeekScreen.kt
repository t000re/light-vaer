package io.github.t000re.vaer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.alpha
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.lightClickable

class WeekViewModel(repository: WeatherRepository) : WeatherViewModel<Destination>(repository)

class WeekScreen(sealedActivity: SealedLightActivity) : LightScreen<Destination, WeekViewModel>(sealedActivity) {

    override val viewModelClass: Class<WeekViewModel>
        get() = WeekViewModel::class.java

    override fun createViewModel(): WeekViewModel {
        val context = lightContext
        return WeekViewModel(WeatherRepository.get(context.dataStore))
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.weather.collectAsState()
        val now by viewModel.now.collectAsState()
        val zone = viewModel.zone

        LightTheme(colors = themeColors) {
            YrScaffold(
                title = state.snapshot.place?.name.orEmpty(),
                current = Destination.WEEK,
                // TODAY is just "back"; MAP goes back to Today, which then opens Map.
                onNavigate = { goBack(it.takeIf { d -> d != Destination.TODAY }) },
                onTitleClick = { navigateTo(::PlaceScreen) },
            ) {
                val forecast = state.snapshot.forecastHere
                val hour = now.epochSecond / 3600
                val fahrenheit = state.snapshot.fahrenheit
                val days = remember(forecast, hour, fahrenheit) {
                    forecast?.let { WeatherMath.week(it, now, zone, fahrenheit = fahrenheit) }.orEmpty()
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    // Figma `Yr / Week – dither icons`: seven rows of 114 from y = 170.
                    Column(
                        modifier = Modifier
                            .padding(horizontal = 80.dpx())
                            .offset(y = contentY(170)),
                    ) {
                        days.forEach { day -> DayRowView(day) { navigateTo({ HourlyScreen(it, day.date) }) } }
                    }
                    StatusLine(statusText(state, now, zone))
                }
            }
        }
    }
}

/** Figma component `Yr / Day row – dither`: day, icon, wind, temperature, 28 apart. */
@Composable
private fun DayRowView(day: DayRow, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().height(114.dpx()).lightClickable(onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(28.dpx()),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LightText(
            text = day.label,
            variant = LightTextVariant.Copy,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(modifier = Modifier.size(WeekIcons.WIDTH.dpx(), WeekIcons.HEIGHT.dpx())) {
            day.illustration?.let { WeekIcon(it) }
        }
        Row(
            modifier = Modifier.width(200.dpx()),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LightText(text = Format.wind(day.windSpeed), variant = LightTextVariant.Paragraph, lighten = true, maxLines = 1)
            Spacer(Modifier.width(10.dpx()))
            // Always the arrow's room, so the m/s line up down the list.
            WindArrowIcon(day.windFrom.takeIf { (day.windSpeed ?: 0) > 0 }, Modifier.alpha(0.6f))
        }
        Cell(Format.temperature(day.temperature), 130, LightTextVariant.Copy, lighten = false)
    }
}

@Composable
private fun Cell(text: String, width: Int, variant: LightTextVariant, lighten: Boolean) {
    LightText(
        text = text,
        variant = variant,
        lighten = lighten,
        align = TextAlign.End,
        maxLines = 1,
        modifier = Modifier.width(width.dpx()),
    )
}
