package io.github.t000re.vaer

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.pow
import kotlin.math.abs
import kotlin.math.roundToInt

data class TodaySummary(
    val temperature: Int?,
    val feelsLike: Int?,
    val windSpeed: Int?,
    /** Where the wind comes from, degrees clockwise from north. */
    val windFrom: Double? = null,
    /** Millimetres in the 90 minutes the chart shows. */
    val rain: Double,
    val symbol: String?,
    /** What Today draws: [symbol], made to agree with [rain] (see [WeatherMath.todayIllustration]). */
    val illustration: Illustration? = WeatherMath.illustration(symbol),
)

data class DayRow(
    val date: LocalDate,
    val label: String,
    val temperature: Int?,
    val precipitation: Double,
    val windSpeed: Int?,
    /** Where the day's strongest wind comes from, degrees clockwise from north. */
    val windFrom: Double? = null,
    /** The day's weather: MET's 6-hour symbol nearest midday, as Yr shows it. */
    val illustration: Illustration? = null,
)

/** One line of the hourly view: a day's heading, or a forecast step. */
sealed interface HourItem {
    val date: LocalDate
}

/** "Today", or e.g. "Thursday 10 Dec". */
data class DayHeader(override val date: LocalDate, val label: String) : HourItem

/** One forecast step: an hour, or a 6-hour block where MET's forecast thins out ([hours] = 6). */
data class HourRow(
    override val date: LocalDate,
    val epochSeconds: Long,
    /** "14:00", or "14–20" for a 6-hour block. */
    val label: String,
    val hours: Int,
    val temperature: Int?,
    val windSpeed: Int?,
    val windFrom: Double?,
    /** Millimetres in the hour (or block). */
    val precipitation: Double,
    val illustration: Illustration?,
) : HourItem

/** How far the wheel has scrolled Today's chart, in 15-minute steps; 0 is now. */
data class ChartScroll(val steps: Int = 0) {
    /** [fine]: hi-fi scrolling, 5-minute clicks, so three times as many of them. */
    fun turn(by: Int, fine: Boolean = false) =
        ChartScroll((steps + by).coerceIn(0, if (fine) WeatherMath.MAX_FINE_STEPS else WeatherMath.MAX_SCROLL_STEPS))
}

/** Weather kinds, as Figma's `Yr / Weather illustration` names them ([asset] was the Figma week icon's file name, kept in design/figma-week-icons). */
enum class Illustration(val asset: String) {
    CLEAR("clear"), PARTLY_CLOUDY("partlycloudy"), CLOUDY("cloudy"), RAIN("rain"), HEAVY_RAIN("heavyrain"),
    SNOW("snow"), FOG("fog"), SLEET("sleet"), THUNDER("thunder"),

    /** Clear and partly cloudy at night: a crescent moon instead of the sun. */
    CLEAR_NIGHT("clear-night"), PARTLY_CLOUDY_NIGHT("partlycloudy-night"),

    /** In polar twilight (polar night's midday): the sun just below the horizon, half a disc on a line. */
    CLEAR_TWILIGHT("clear-twilight"), PARTLY_CLOUDY_TWILIGHT("partlycloudy-twilight"),
}

/** Pure functions from MET data to what the screens show. Everything here is unit tested. */
object WeatherMath {
    const val NOWCAST_STEP_SECONDS = 5 * 60L
    const val NOWCAST_POINTS = 19 // 0, 5, …, 90 min
    private const val DAY_START_HOUR = 6
    private const val DAY_END_HOUR = 18

    /** The step that covers [now]: the latest one at or before it. */
    fun currentIndex(steps: List<ForecastStep>, now: Instant): Int {
        val t = now.epochSecond
        val i = steps.indexOfLast { it.epochSeconds <= t }
        return if (i >= 0) i else 0
    }

    /**
     * [at] picks the forecast hour (now unless scrolled); the rain is always the rest of today.
     * Temperatures in °F with [fahrenheit], converted before rounding.
     */
    fun today(forecast: Forecast, now: Instant, zone: ZoneId, at: Instant = now, fahrenheit: Boolean = false): TodaySummary? {
        val steps = forecast.steps
        if (steps.isEmpty()) return null
        val current = steps[currentIndex(steps, at)]
        val temperature = current.temperature
        val wind = current.windSpeed
        val feelsLike = current.feelsLike
            ?: if (temperature != null && wind != null) windChill(temperature, wind) else temperature
        val today = now.atZone(zone).toLocalDate()
        return TodaySummary(
            temperature = temperature?.inUnit(fahrenheit)?.roundSigned(),
            feelsLike = feelsLike?.inUnit(fahrenheit)?.roundSigned(),
            windSpeed = wind?.roundToInt(),
            windFrom = current.windFrom,
            rain = precipitationByDay(steps, now, zone)[today] ?: 0.0,
            symbol = current.symbol1h ?: current.symbol6h,
        )
    }

    fun week(forecast: Forecast, now: Instant, zone: ZoneId, days: Int = 7, fahrenheit: Boolean = false): List<DayRow> {
        val steps = forecast.steps
        if (steps.isEmpty()) return emptyList()
        val upcoming = steps.drop(currentIndex(steps, now))
        val precipitation = precipitationByDay(steps, now, zone)
        val today = now.atZone(zone).toLocalDate()

        return (0 until days).mapNotNull { offset ->
            val date = today.plusDays(offset.toLong())
            val onDate = upcoming.filter { it.localDate(zone) == date }
            if (onDate.isEmpty()) return@mapNotNull null
            val daytime = onDate.filter { it.localHour(zone) in DAY_START_HOUR..DAY_END_HOUR }

            // Highest daytime temperature, like Yr: instants during the day, plus the
            // 6-hour maxima of blocks that mostly (4 hours or more) fall within the day. MET's
            // 6-hour steps start at 02/08/14/20 in summer time in Norway, so the 14–20 block,
            // which holds the afternoon peak, must count.
            val tempCandidates = daytime.mapNotNull { it.temperature } +
                onDate.filter { it.localHour(zone) in (DAY_START_HOUR - 2)..(DAY_END_HOUR - 4) }
                    .mapNotNull { it.temperatureMax6h }
            val temperature = tempCandidates.maxOrNull()
                ?: onDate.mapNotNull { it.temperature }.maxOrNull()

            val windiest = daytime.filter { it.windSpeed != null }.maxByOrNull { it.windSpeed!! }
                ?: onDate.filter { it.windSpeed != null }.maxByOrNull { it.windSpeed!! }
            val wind = windiest?.windSpeed

            DayRow(
                date = date,
                label = if (offset == 0) "Today" else dayName(date.dayOfWeek),
                temperature = temperature?.inUnit(fahrenheit)?.roundSigned(),
                precipitation = precipitation[date] ?: 0.0,
                windSpeed = wind?.roundToInt(),
                windFrom = windiest?.windFrom,
                illustration = illustration(daySymbol(onDate, zone)),
            )
        }
    }

    /**
     * Every forecast step from the current hour on, with a heading at the start of each local
     * day: hourly for the first ~2.5 days, then MET's 6-hour blocks. Temperatures in °F with
     * [fahrenheit].
     */
    fun hours(forecast: Forecast, now: Instant, zone: ZoneId, fahrenheit: Boolean = false): List<HourItem> {
        val steps = forecast.steps
        if (steps.isEmpty()) return emptyList()
        val today = now.atZone(zone).toLocalDate()
        val items = mutableListOf<HourItem>()
        var lastDate: LocalDate? = null
        for (step in steps.drop(currentIndex(steps, now))) {
            val date = step.localDate(zone)
            if (date != lastDate) {
                items += DayHeader(date, dayLabel(date, today))
                lastDate = date
            }
            val hourly = step.symbol1h != null || step.precipitation1h != null
            val time = Instant.ofEpochSecond(step.epochSeconds).atZone(zone)
            items += HourRow(
                date = date,
                epochSeconds = step.epochSeconds,
                label = if (hourly) "%02d:%02d".format(time.hour, time.minute) else "%02d–%02d".format(time.hour, (time.hour + 6) % 24),
                hours = if (hourly) 1 else 6,
                temperature = step.temperature?.inUnit(fahrenheit)?.roundSigned(),
                windSpeed = step.windSpeed?.roundToInt(),
                windFrom = step.windFrom,
                precipitation = (if (hourly) step.precipitation1h else step.precipitation6h ?: step.precipitation1h) ?: 0.0,
                illustration = illustration(if (hourly) step.symbol1h ?: step.symbol6h else step.symbol6h ?: step.symbol1h),
            )
        }
        return items
    }

    private fun dayLabel(date: LocalDate, today: LocalDate): String =
        if (date == today) "Today"
        else date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.ENGLISH) + " " + date.dayOfMonth + " " +
            date.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

    /**
     * The symbol for a day: the 6-hour symbol of the step nearest 12:00 local time (Yr shows the
     * 12–18 block), else the nearest hourly one. For today late in the day that is simply the
     * next step.
     */
    private fun daySymbol(onDate: List<ForecastStep>, zone: ZoneId): String? {
        fun nearestNoon(steps: List<ForecastStep>) = steps.minByOrNull { abs(it.localHour(zone) - 12) }
        return nearestNoon(onDate.filter { it.symbol6h != null })?.symbol6h
            ?: nearestNoon(onDate.filter { it.symbol1h != null })?.symbol1h
    }

    /**
     * Precipitation per local day from the current hour onwards. Uses hourly amounts while
     * they exist and 6-hour amounts after that, never counting the same hour twice. A 6-hour
     * block that crosses midnight is split evenly over its hours.
     */
    fun precipitationByDay(steps: List<ForecastStep>, now: Instant, zone: ZoneId): Map<LocalDate, Double> {
        if (steps.isEmpty()) return emptyMap()
        val totals = mutableMapOf<LocalDate, Double>()
        var coveredUntil = Long.MIN_VALUE
        for (step in steps.drop(currentIndex(steps, now))) {
            val t = step.epochSeconds
            if (t < coveredUntil) continue
            val hourly = step.precipitation1h
            val sixHourly = step.precipitation6h
            when {
                hourly != null -> {
                    totals.merge(dateOf(t, zone), hourly, Double::plus)
                    coveredUntil = t + HOUR
                }
                sixHourly != null -> {
                    for (h in 0 until 6) {
                        totals.merge(dateOf(t + h * HOUR, zone), sixHourly / 6, Double::plus)
                    }
                    coveredUntil = t + 6 * HOUR
                }
            }
        }
        return totals
    }

    /**
     * Wind chill (JAG/TI, as used by MET and Environment Canada). Only defined for
     * temperatures at or below 10 °C and wind above 4.8 km/h; otherwise the air temperature.
     */
    fun windChill(temperature: Double, windSpeedMs: Double): Double {
        val kmh = windSpeedMs * 3.6
        if (temperature > 10.0 || kmh <= 4.8) return temperature
        val v = kmh.pow(0.16)
        return 13.12 + 0.6215 * temperature - 11.37 * v + 0.3965 * temperature * v
    }

    /**
     * MET `symbol_code` → illustration. Null when there is no symbol. Clear sky, fair and partly
     * cloudy keep MET's `_night` (a moon) and `_polartwilight` (the sun on the horizon); for
     * the rest the time of day doesn't change the picture.
     */
    fun illustration(symbolCode: String?): Illustration? {
        val lower = symbolCode?.lowercase() ?: return null
        val code = lower
            .substringBefore("_day")
            .substringBefore("_night")
            .substringBefore("_polartwilight")
        val night = lower.endsWith("_night")
        val twilight = lower.endsWith("_polartwilight")
        return when {
            code.endsWith("thunder") -> Illustration.THUNDER
            "sleet" in code -> Illustration.SLEET
            "snow" in code -> Illustration.SNOW
            code.startsWith("heavyrain") -> Illustration.HEAVY_RAIN
            "rain" in code || code.endsWith("showers") -> Illustration.RAIN
            "fog" in code -> Illustration.FOG
            "partlycloudy" in code -> when {
                night -> Illustration.PARTLY_CLOUDY_NIGHT
                twilight -> Illustration.PARTLY_CLOUDY_TWILIGHT
                else -> Illustration.PARTLY_CLOUDY
            }
            "cloudy" in code -> Illustration.CLOUDY
            "clearsky" in code || "fair" in code -> when {
                night -> Illustration.CLEAR_NIGHT
                twilight -> Illustration.CLEAR_TWILIGHT
                else -> Illustration.CLEAR
            }
            else -> null
        }
    }

    /**
     * Today's illustration: the forecast hour's [symbol], made to agree with the [rain] shown
     * beside it (the 90 minutes from the radar nowcast where there is one, which knows better
     * than the hourly forecast). A wet symbol with nothing in the window (what reads "0 mm")
     * becomes cloud, or sun and cloud for showers; a dry one with something in the window
     * becomes snow at 0 °C or below, sleet under 2 °C, else rain, heavy from 5 mm.
     */
    fun todayIllustration(symbol: String?, rain: Double, temperatureCelsius: Double?): Illustration? {
        val kind = illustration(symbol)
        val wet = rain >= Format.MIN_PRECIPITATION
        return when {
            // Dry showers: the sky between them, at the symbol's time of day ("rainshowers_night" → moon and cloud).
            kind in WET && !wet -> if ("showers" in symbol.orEmpty()) illustration("partlycloudy_" + symbol.orEmpty().substringAfterLast('_')) else Illustration.CLOUDY
            kind !in WET && wet -> when {
                temperatureCelsius != null && temperatureCelsius <= 0.0 -> Illustration.SNOW
                temperatureCelsius != null && temperatureCelsius < 2.0 -> Illustration.SLEET
                rain >= HEAVY_RAIN_MM -> Illustration.HEAVY_RAIN
                else -> Illustration.RAIN
            }
            else -> kind
        }
    }

    private val WET = setOf(Illustration.RAIN, Illustration.HEAVY_RAIN, Illustration.SNOW, Illustration.SLEET, Illustration.THUNDER)
    private const val HEAVY_RAIN_MM = 5.0

    /** First point of the chart: the 5-minute step that covers [now], on the nowcast's grid. */
    fun chartStart(nowcast: Nowcast?, now: Instant): Long {
        val t = now.epochSecond
        return t - Math.floorMod(t - (nowcast?.startEpochSeconds ?: 0L), NOWCAST_STEP_SECONDS)
    }

    /**
     * The scrollable chart: a rain rate (mm/h) every 5 minutes from [chartStart] to 12 h 90 min
     * ahead. It comes from the radar nowcast as far as that reaches, then from the hourly
     * forecast, and is 0 where neither has data. Null without radar coverage, so the chart can
     * say so.
     */
    /**
     * What the chart says instead of rain when [chartStrip] has none: no radar reaches the
     * place; nothing yet while the first nowcast loads; otherwise the radar is out for now.
     */
    fun chartMessage(nowcast: Nowcast?, loading: Boolean): String = when {
        nowcast?.coverage == RadarCoverage.NOT_AVAILABLE -> "No radar coverage here"
        nowcast == null && loading -> ""
        else -> "Radar unavailable right now"
    }

    fun chartStrip(nowcast: Nowcast?, forecast: Forecast?, now: Instant): List<Double>? {
        val radar = nowcast?.takeIf { it.coverage == RadarCoverage.OK } ?: return null
        val start = chartStart(radar, now)
        val steps = forecast?.steps.orEmpty()
        return List(STRIP_POINTS) { rateAt(radar, steps, start + it * NOWCAST_STEP_SECONDS) ?: 0.0 }
    }

    /**
     * How many minutes past [startEpochSeconds] the chart's window starts after [scrollSteps]
     * clicks: 0 at rest; the first click goes to the next quarter hour on the local clock and
     * each further click 15 minutes on, so the chosen time always reads :00, :15, :30 or :45.
     * With [fine] (hi-fi scrolling) the same in 5-minute steps: :00, :05, :10 …
     */
    fun scrollMinutes(startEpochSeconds: Long, zone: ZoneId, scrollSteps: Int, fine: Boolean = false): Int {
        if (scrollSteps <= 0) return 0
        val stepMinutes = if (fine) FINE_STEP_MINUTES else SCROLL_STEP_MINUTES
        val step = stepMinutes * 60L
        val local = startEpochSeconds + zone.rules.getOffset(Instant.ofEpochSecond(startEpochSeconds)).totalSeconds
        val toFirst = step - Math.floorMod(local, step)
        return (toFirst / 60).toInt() + (scrollSteps - 1) * stepMinutes
    }

    /**
     * Today's numbers for the time the chart's window starts at, [scrollSteps] clicks ahead
     * (see [scrollMinutes]): the forecast hour at that time and the rain in the 90 minutes
     * from it, the same window the chart shows. At rest that is the weather now.
     */
    fun todayAt(
        forecast: Forecast,
        nowcast: Nowcast?,
        now: Instant,
        zone: ZoneId,
        scrollSteps: Int,
        fahrenheit: Boolean = false,
        fine: Boolean = false,
    ): TodaySummary? {
        val chart = chartStart(nowcast, now)
        val start = chart + scrollMinutes(chart, zone, scrollSteps, fine) * 60L
        val at = Instant.ofEpochSecond(maxOf(start, now.epochSecond))
        val summary = today(forecast, now, zone, at = at, fahrenheit = fahrenheit) ?: return null
        val rain = rainIn(nowcast, forecast, start)
        val celsius = forecast.steps[currentIndex(forecast.steps, at)].temperature
        return summary.copy(rain = rain, illustration = todayIllustration(summary.symbol, rain, celsius))
    }

    /** Millimetres in the 90 minutes from [from], from the same sources as the chart. */
    fun rainIn(nowcast: Nowcast?, forecast: Forecast?, from: Long): Double {
        val radar = nowcast?.takeIf { it.coverage == RadarCoverage.OK }
        val steps = forecast?.steps.orEmpty()
        return (0 until NOWCAST_POINTS - 1).sumOf {
            (rateAt(radar, steps, from + it * NOWCAST_STEP_SECONDS) ?: 0.0) * NOWCAST_STEP_SECONDS / HOUR
        }
    }

    private fun rateAt(radar: Nowcast?, steps: List<ForecastStep>, t: Long): Double? {
        if (radar != null && t >= radar.startEpochSeconds) {
            val i = ((t - radar.startEpochSeconds) / NOWCAST_STEP_SECONDS).toInt()
            if (i < radar.rates.size) return radar.rates[i]
        }
        val step = steps.lastOrNull { it.epochSeconds <= t } ?: return null
        // Millimetres in the hour is the hour's average rate in mm/h.
        return step.precipitation1h ?: step.precipitation6h?.div(6)
    }

    /** Celsius to °F when [fahrenheit]. */
    fun Double.inUnit(fahrenheit: Boolean): Double = if (fahrenheit) this * 9 / 5 + 32 else this

    const val SCROLL_STEP_MINUTES = 15
    /** 12 hours ahead. */
    const val MAX_SCROLL_STEPS = 48
    /** Hi-fi scrolling: 5 minutes a click, the same 12 hours. */
    const val FINE_STEP_MINUTES = 5
    const val MAX_FINE_STEPS = MAX_SCROLL_STEPS * SCROLL_STEP_MINUTES / FINE_STEP_MINUTES
    /** Scroll steps in one 90-minute window. */
    const val STEPS_PER_WINDOW = 90 / SCROLL_STEP_MINUTES
    const val STRIP_POINTS = (MAX_SCROLL_STEPS * SCROLL_STEP_MINUTES + 90) / 5 + 1

    /** Chart height 0..1: square root so light rain is visible, 5 mm/h fills the chart. */
    fun nowcastLevel(rateMmPerHour: Double): Float =
        kotlin.math.sqrt((rateMmPerHour / MAX_NOWCAST_RATE).coerceIn(0.0, 1.0)).toFloat()

    const val MAX_NOWCAST_RATE = 5.0

    private fun dayName(day: DayOfWeek) = day.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)

    private fun dateOf(epochSeconds: Long, zone: ZoneId) = Instant.ofEpochSecond(epochSeconds).atZone(zone).toLocalDate()

    private fun ForecastStep.localDate(zone: ZoneId) = dateOf(epochSeconds, zone)

    private fun ForecastStep.localHour(zone: ZoneId) = Instant.ofEpochSecond(epochSeconds).atZone(zone).hour

    /** Rounds half away from zero, and never yields "-0". */
    private fun Double.roundSigned(): Int {
        val r = if (this < 0) -(-this).roundToInt() else roundToInt()
        return if (r == 0) 0 else r
    }

    private const val HOUR = 3600L
}

object Format {
    fun temperature(value: Int?) = value?.let { "$it°" } ?: "–"

    /** Less than this reads "0 mm". */
    const val MIN_PRECIPITATION = 0.05

    fun precipitation(mm: Double): String =
        if (mm < MIN_PRECIPITATION) "0 mm" else String.format(Locale.US, "%.1f mm", mm)

    fun wind(value: Int?) = value?.let { "$it m/s" } ?: "–"
}
