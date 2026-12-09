package io.github.t000re.vaer

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WeatherMathTest {
    private val oslo = ZoneId.of("Europe/Oslo")

    private fun t(iso: String) = Instant.parse(iso).epochSecond

    private fun hourly(iso: String, temp: Double, wind: Double = 3.0, rain: Double? = 0.0, max6: Double? = null) =
        ForecastStep(epochSeconds = t(iso), temperature = temp, windSpeed = wind, precipitation1h = rain, precipitation6h = rain?.times(6), temperatureMax6h = max6, symbol1h = "rain")

    @Test
    fun `today uses the step covering now and sums the rest of the day`() {
        // Winter: Oslo is UTC+1, so 22:00Z is the last hour of the local day.
        val steps = listOf(
            hourly("2026-12-08T12:00:00Z", 6.6, rain = 0.5),
            hourly("2026-12-08T13:00:00Z", 7.4, wind = 5.4, rain = 0.4),
            hourly("2026-12-08T21:00:00Z", 5.0, rain = 0.3),
            hourly("2026-12-08T22:00:00Z", 5.0, rain = 0.5),
            hourly("2026-12-08T23:00:00Z", 5.0, rain = 9.0), // tomorrow, local time
        )
        val today = WeatherMath.today(Forecast(steps, 0), Instant.parse("2026-12-08T13:40:00Z"), oslo)!!
        assertEquals(7, today.temperature)
        assertEquals(5, today.windSpeed)
        assertEquals(1.2, today.rain, 1e-9)
    }

    @Test
    fun `hourly and six-hourly amounts are not double counted`() {
        val steps = listOf(
            ForecastStep(t("2026-12-10T10:00:00Z"), 1.0, windSpeed = 1.0, precipitation1h = 1.0, precipitation6h = 50.0),
            ForecastStep(t("2026-12-10T11:00:00Z"), 1.0, windSpeed = 1.0, precipitation1h = null, precipitation6h = 6.0),
            // Covered by the 6-hour block above: skipped.
            ForecastStep(t("2026-12-10T12:00:00Z"), 1.0, windSpeed = 1.0, precipitation1h = null, precipitation6h = 99.0),
            ForecastStep(t("2026-12-10T17:00:00Z"), 1.0, windSpeed = 1.0, precipitation1h = null, precipitation6h = 1.2),
        )
        val totals = WeatherMath.precipitationByDay(steps, Instant.parse("2026-12-10T10:00:00Z"), oslo)
        assertEquals(8.2, totals[LocalDate.of(2026, 12, 10)]!!, 1e-9)
    }

    @Test
    fun `six-hour block across midnight is split by hour`() {
        val steps = listOf(ForecastStep(t("2026-12-12T18:00:00Z"), 1.0, windSpeed = 1.0, precipitation6h = 6.0))
        val totals = WeatherMath.precipitationByDay(steps, Instant.parse("2026-12-12T18:00:00Z"), oslo)
        // 19:00–24:00 local: 5 hours today, 1 hour after midnight.
        assertEquals(5.0, totals[LocalDate.of(2026, 12, 12)]!!, 1e-9)
        assertEquals(1.0, totals[LocalDate.of(2026, 12, 13)]!!, 1e-9)
    }

    @Test
    fun `week takes the highest daytime temperature and labels days`() {
        val steps = listOf(
            hourly("2026-12-08T13:00:00Z", 7.0),
            hourly("2026-12-09T03:00:00Z", 12.0), // night: ignored
            hourly("2026-12-09T08:00:00Z", 5.6, wind = 8.0),
            hourly("2026-12-09T11:00:00Z", 6.2, wind = 4.0, max6 = 6.4),
            ForecastStep(t("2026-12-14T06:00:00Z"), 1.0, windSpeed = 2.0, precipitation6h = 0.0, temperatureMax6h = 2.4),
        )
        val week = WeatherMath.week(Forecast(steps, 0), Instant.parse("2026-12-08T13:10:00Z"), oslo)
        assertEquals(listOf("Today", "Wed", "Mon"), week.map { it.label })
        assertEquals(6, week[1].temperature)
        assertEquals(8, week[1].windSpeed)
        assertEquals(2, week[2].temperature)
    }

    @Test
    fun `the week's high counts the afternoon block in summer time`() {
        val oslo = java.time.ZoneId.of("Europe/Oslo")
        // CEST: 6-hour steps at 08 and 14 local; the 14–20 block holds the 23° peak.
        val steps = listOf(
            ForecastStep(t("2026-07-14T06:00:00Z"), 15.0, windSpeed = 2.0, precipitation6h = 0.0, temperatureMax6h = 19.0, symbol6h = "clearsky_day"),
            ForecastStep(t("2026-07-14T12:00:00Z"), 21.0, windSpeed = 2.0, precipitation6h = 0.0, temperatureMax6h = 23.0, symbol6h = "clearsky_day"),
            ForecastStep(t("2026-07-14T18:00:00Z"), 17.0, windSpeed = 2.0, precipitation6h = 0.0, temperatureMax6h = 18.0, symbol6h = "clearsky_day"),
        )
        val days = WeatherMath.week(Forecast(steps, 0), Instant.parse("2026-07-14T05:00:00Z"), oslo)
        assertEquals(23, days.first().temperature)
    }

    @Test
    fun `the chart says why it has no rain`() {
        val none = Nowcast(0, emptyList(), RadarCoverage.NOT_AVAILABLE, 0)
        val out = Nowcast(0, emptyList(), RadarCoverage.TEMPORARILY_UNAVAILABLE, 0)
        assertEquals("No radar coverage here", WeatherMath.chartMessage(none, loading = false))
        assertEquals("Radar unavailable right now", WeatherMath.chartMessage(out, loading = false))
        assertEquals("", WeatherMath.chartMessage(null, loading = true))
        assertEquals("Radar unavailable right now", WeatherMath.chartMessage(null, loading = false))
    }

    @Test
    fun `hours run from now with a heading per day, then 6-hour blocks`() {
        val oslo = java.time.ZoneId.of("Europe/Oslo")
        val steps = listOf(
            hourly("2026-12-09T21:00:00Z", 3.0, rain = 0.4),
            hourly("2026-12-09T22:00:00Z", 2.0),
            hourly("2026-12-09T23:00:00Z", 1.0),
            ForecastStep(t("2026-12-10T06:00:00Z"), 0.0, windSpeed = 4.0, precipitation6h = 1.2, symbol6h = "snow"),
        )
        val items = WeatherMath.hours(Forecast(steps, 0), Instant.parse("2026-12-09T21:30:00Z"), oslo)
        assertEquals(listOf("Today", "22:00", "23:00"), items.take(3).map { (it as? DayHeader)?.label ?: (it as HourRow).label })
        val tomorrow = items[3] as DayHeader
        assertEquals("Thursday 10 Dec", tomorrow.label)
        assertEquals(listOf("00:00", "07–13"), items.drop(4).map { (it as HourRow).label })
        assertEquals(6, (items.last() as HourRow).hours)
        assertEquals(1.2, (items.last() as HourRow).precipitation)
        assertEquals(0.4, (items[1] as HourRow).precipitation)
    }

    @Test
    fun `data fetched for another place isn't shown for the chosen one`() {
        val forecast = Forecast(listOf(hourly("2026-12-09T12:00:00Z", 5.0)), 0)
        val oslo = Place(59.91, 10.75, "Oslo")
        val tokyo = Place(35.68, 139.69, "Tokyo")
        val there = Snapshot(place = oslo, forecast = forecast, forecastPlace = oslo.coordinates())
        assertEquals(forecast, there.forecastHere)
        assertNull(there.copy(place = tokyo).forecastHere)
        assertNull(there.copy(place = tokyo).nowcastHere)
    }

    @Test
    fun `NEXRAD reaches the US and its neighbours, not the whole box`() {
        assertTrue(Conus.contains(39.74, -104.99)) // Denver
        assertTrue(Conus.contains(43.65, -79.38)) // Toronto, from Buffalo
        assertTrue(Conus.contains(49.28, -123.12)) // Vancouver, from Seattle
        assertFalse(Conus.contains(25.67, -100.31)) // Monterrey
        assertFalse(Conus.contains(25.05, -77.35)) // Nassau
        assertFalse(Conus.contains(35.0, -70.0)) // open Atlantic
    }

    @Test
    fun `hi-fi scrolling goes 5 minutes a click over the same 12 hours`() {
        val oslo = java.time.ZoneId.of("Europe/Oslo")
        val start = t("2026-12-08T13:41:00Z") // 14:41 local
        assertEquals(0, WeatherMath.scrollMinutes(start, oslo, 0, fine = true))
        assertEquals(4, WeatherMath.scrollMinutes(start, oslo, 1, fine = true)) // 14:45
        assertEquals(9, WeatherMath.scrollMinutes(start, oslo, 2, fine = true)) // 14:50
        assertEquals(WeatherMath.MAX_FINE_STEPS, generateSequence(ChartScroll()) { it.turn(1, fine = true) }.take(500).last().steps)
        assertTrue(WeatherMath.scrollMinutes(start, oslo, WeatherMath.MAX_FINE_STEPS, fine = true) + 90 <= NowcastGeometry.STRIP_MINUTES)
        assertEquals(MapMode.SMOOTH, MapMode.of("SMOOTH"))
        assertEquals(MapMode.CLASSIC, MapMode.of("nonsense"))
    }

    @Test
    fun `the illustration agrees with the amount shown`() {
        // Narvik: the forecast hour says light sleet, the radar shows nothing in the 90 minutes.
        assertEquals(Illustration.CLOUDY, WeatherMath.todayIllustration("lightsleet", 0.02, 1.8))
        assertEquals(Illustration.PARTLY_CLOUDY, WeatherMath.todayIllustration("lightrainshowers_day", 0.0, 8.0))
        assertEquals(Illustration.PARTLY_CLOUDY_NIGHT, WeatherMath.todayIllustration("rainshowers_night", 0.0, 8.0))
        assertEquals(Illustration.PARTLY_CLOUDY_TWILIGHT, WeatherMath.todayIllustration("snowshowers_polartwilight", 0.0, -3.0))
        assertEquals(Illustration.SLEET, WeatherMath.todayIllustration("lightsleet", 0.3, 1.8))
        // A dry symbol with rain on the radar: by temperature, heavy from 5 mm.
        assertEquals(Illustration.SNOW, WeatherMath.todayIllustration("cloudy", 0.4, -1.0))
        assertEquals(Illustration.SLEET, WeatherMath.todayIllustration("cloudy", 0.4, 1.0))
        assertEquals(Illustration.RAIN, WeatherMath.todayIllustration("partlycloudy_day", 0.4, 9.0))
        assertEquals(Illustration.HEAVY_RAIN, WeatherMath.todayIllustration("cloudy", 6.0, 9.0))
        // Agreeing already: unchanged.
        assertEquals(Illustration.CLEAR, WeatherMath.todayIllustration("clearsky_day", 0.0, 5.0))
        assertEquals(Illustration.SNOW, WeatherMath.todayIllustration("snow", 1.0, -3.0))
    }

    @Test
    fun `fahrenheit converts before rounding`() {
        val steps = listOf(ForecastStep(t("2026-12-10T10:00:00Z"), 1.4, feelsLike = -2.6, windSpeed = 3.0, symbol1h = "cloudy"))
        val now = java.time.Instant.parse("2026-12-10T10:10:00Z")
        val zone = java.time.ZoneId.of("Europe/Oslo")
        val f = WeatherMath.today(Forecast(steps, 0), now, zone, fahrenheit = true)!!
        assertEquals(35, f.temperature) // 34.52
        assertEquals(27, f.feelsLike) // 27.32
        assertEquals(1, WeatherMath.today(Forecast(steps, 0), now, zone)!!.temperature)
        assertEquals(35, WeatherMath.week(Forecast(steps, 0), now, zone, fahrenheit = true).first().temperature)
    }

    @Test
    fun `each day gets the 6-hour symbol nearest midday`() {
        val steps = listOf(
            ForecastStep(t("2026-12-09T05:00:00Z"), 3.0, windSpeed = 2.0, symbol1h = "fog", symbol6h = "fog"), // 06 local
            ForecastStep(t("2026-12-09T11:00:00Z"), 5.0, windSpeed = 4.0, symbol1h = "cloudy", symbol6h = "lightrain"), // 12
            ForecastStep(t("2026-12-09T17:00:00Z"), 4.0, windSpeed = 3.0, symbol1h = "clearsky_night", symbol6h = "clearsky_night"), // 18
            ForecastStep(t("2026-12-10T08:00:00Z"), 1.0, windSpeed = 1.0, symbol1h = "heavysnow"), // only hourly
        )
        val week = WeatherMath.week(Forecast(steps, 0), Instant.parse("2026-12-09T04:00:00Z"), oslo)
        assertEquals(listOf(Illustration.RAIN, Illustration.SNOW), week.map { it.illustration })
    }

    @Test
    fun `wind chill only applies when cold and windy`() {
        assertEquals(15.0, WeatherMath.windChill(15.0, 10.0))
        assertEquals(5.0, WeatherMath.windChill(5.0, 1.0))
        val chill = WeatherMath.windChill(5.0, 5.0)
        assertTrue(chill < 5.0 && chill > 0.0, "got $chill")
    }

    @Test
    fun `symbol codes map to illustrations`() {
        assertEquals(Illustration.CLEAR, WeatherMath.illustration("clearsky_day"))
        assertEquals(Illustration.CLEAR_NIGHT, WeatherMath.illustration("fair_night"))
        assertEquals(Illustration.PARTLY_CLOUDY_TWILIGHT, WeatherMath.illustration("partlycloudy_polartwilight"))
        assertEquals(Illustration.CLEAR_TWILIGHT, WeatherMath.illustration("clearsky_polartwilight"))
        assertEquals(Illustration.PARTLY_CLOUDY_NIGHT, WeatherMath.illustration("partlycloudy_night"))
        assertEquals(Illustration.CLEAR, WeatherMath.illustration("clearsky_day"))
        assertEquals(Illustration.CLOUDY, WeatherMath.illustration("cloudy"))
        assertEquals(Illustration.FOG, WeatherMath.illustration("fog"))
        assertEquals(Illustration.HEAVY_RAIN, WeatherMath.illustration("heavyrainshowers_day"))
        assertEquals(Illustration.THUNDER, WeatherMath.illustration("lightrainandthunder"))
        assertEquals(Illustration.THUNDER, WeatherMath.illustration("heavysleetshowersandthunder_day"))
        assertEquals(Illustration.SLEET, WeatherMath.illustration("lightsleet"))
        assertEquals(Illustration.SNOW, WeatherMath.illustration("heavysnowshowers_night"))
        assertEquals(Illustration.RAIN, WeatherMath.illustration("lightrainshowers_day"))
        assertEquals(Illustration.RAIN, WeatherMath.illustration("rain"))
        assertEquals(Illustration.SLEET, WeatherMath.illustration("heavysleet"))
        assertEquals(Illustration.SNOW, WeatherMath.illustration("snowshowers_night"))
        assertNull(WeatherMath.illustration(null))
    }

    @Test
    fun `chart strip starts at the step covering now and needs radar coverage`() {
        val nowcast = Nowcast(t("2026-12-08T13:30:00Z"), List(23) { it.toDouble() }, RadarCoverage.OK, 0)
        val now = Instant.parse("2026-12-08T13:41:00Z")
        assertEquals(t("2026-12-08T13:40:00Z"), WeatherMath.chartStart(nowcast, now))
        val strip = WeatherMath.chartStrip(nowcast, null, now)!!
        assertEquals(WeatherMath.STRIP_POINTS, strip.size)
        assertEquals(163, strip.size) // 12 h 90 min of 5-minute steps
        assertEquals(2.0, strip.first())
        assertEquals(20.0, strip[18]) // 90 min
        assertEquals(0.0, strip.last()) // no forecast to fall back on
        assertNull(WeatherMath.chartStrip(nowcast.copy(coverage = RadarCoverage.NOT_AVAILABLE), null, now))
        assertNull(WeatherMath.chartStrip(null, null, now))
    }

    @Test
    fun formatting() {
        assertEquals("7°", Format.temperature(7))
        assertEquals("-3°", Format.temperature(-3))
        assertEquals("0 mm", Format.precipitation(0.04))
        assertEquals("12.8 mm", Format.precipitation(12.84))
        assertEquals("5 m/s", Format.wind(5))
    }

    @Test
    fun `parses locationforecast and nowcast`() {
        val lf = """{"properties":{"timeseries":[{"time":"2026-12-08T13:00:00Z","data":{
            "instant":{"details":{"air_temperature":2.2,"apparent_air_temperature":0.4,"wind_speed":0.9}},
            "next_1_hours":{"summary":{"symbol_code":"partlycloudy_day"},"details":{"precipitation_amount":0.1}},
            "next_6_hours":{"summary":{"symbol_code":"lightrain"},"details":{"air_temperature_max":2.3,"precipitation_amount":2.3}}}}]}}"""
        val step = MetApi.parseLocationforecast(lf, Instant.EPOCH).steps.single()
        assertEquals(2.2, step.temperature)
        assertEquals(0.4, step.feelsLike)
        assertEquals(2.3, step.temperatureMax6h)
        assertEquals("partlycloudy_day", step.symbol1h)

        val nc = """{"properties":{"meta":{"radar_coverage":"ok"},"timeseries":[
            {"time":"2026-12-08T13:30:00Z","data":{"instant":{"details":{"precipitation_rate":0.4}}}},
            {"time":"2026-12-08T13:35:00Z","data":{"instant":{"details":{"precipitation_rate":1.1}}}}]}}"""
        val nowcast = MetApi.parseNowcast(nc, Instant.EPOCH)
        assertEquals(RadarCoverage.OK, nowcast.coverage)
        assertEquals(listOf(0.4, 1.1), nowcast.rates)
    }

    private val nowcast = Nowcast(t("2026-12-08T13:30:00Z"), List(23) { 9.0 }, RadarCoverage.OK, 0)
    private val forecast = Forecast(
        listOf(
            hourly("2026-12-08T13:00:00Z", 4.0, wind = 2.0, rain = 0.0),
            hourly("2026-12-08T14:00:00Z", 6.0, wind = 4.0, rain = 1.0),
            hourly("2026-12-08T15:00:00Z", 8.0, wind = 6.0, rain = 2.0),
            hourly("2026-12-08T16:00:00Z", 9.0, wind = 8.0, rain = 3.0),
        ),
        0,
    )
    private val at1341 = Instant.parse("2026-12-08T13:41:00Z")

    @Test
    fun `strip takes rain from the hourly forecast beyond the nowcast`() {
        // Nowcast covers 13:30 … 15:20 (23 steps); the strip starts at 13:40.
        val strip = WeatherMath.chartStrip(nowcast, forecast, at1341)!!
        assertEquals(9.0, strip[20]) // 15:20, last nowcast step
        assertEquals(2.0, strip[21]) // 15:25, forecast hour 15
        assertEquals(3.0, strip[28]) // 16:00
        assertEquals(3.0, strip.last()) // the last forecast hour holds
    }

    @Test
    fun `stats follow the time the chart's window starts at`() {
        // At rest: the weather now, and the rain in the 90 minutes the chart shows.
        val atRest = WeatherMath.todayAt(forecast, nowcast, at1341, oslo, 0)!!
        assertEquals(WeatherMath.today(forecast, at1341, oslo)!!.temperature, atRest.temperature)
        assertEquals(4, atRest.temperature)
        assertEquals(WeatherMath.rainIn(nowcast, forecast, t("2026-12-08T13:40:00Z")), atRest.rain, 1e-9)

        // 7 clicks: 14:45 local (13:45Z) and six quarters on, 15:15Z; the window is 15:15 … 16:45.
        val later = WeatherMath.todayAt(forecast, nowcast, at1341, oslo, 7)!!
        assertEquals(8, later.temperature)
        assertEquals(6, later.windSpeed)
        // 5-minute steps: 15:15, 15:20 from the nowcast (9 mm/h), 15:25–15:55 forecast 2 mm/h (7),
        // 16:00–16:40 forecast 3 mm/h (9); each step is 1/12 h.
        assertEquals((2 * 9.0 + 7 * 2.0 + 9 * 3.0) / 12, later.rain, 1e-9)
    }

    @Test
    fun `the first click goes to the next quarter hour, then 15 minutes a click`() {
        val start = t("2026-12-08T13:40:00Z") // 14:40 in Oslo
        assertEquals(0, WeatherMath.scrollMinutes(start, oslo, 0))
        assertEquals(5, WeatherMath.scrollMinutes(start, oslo, 1)) // 14:45
        assertEquals(20, WeatherMath.scrollMinutes(start, oslo, 2)) // 15:00
        // A start on the quarter hour skips to the next one; it is "now" already.
        assertEquals(15, WeatherMath.scrollMinutes(t("2026-12-08T13:45:00Z"), oslo, 1))
        // Quarter hours on the local clock: Kathmandu is UTC+5:45, so 08:00Z is 13:45 there.
        assertEquals(15, WeatherMath.scrollMinutes(t("2026-12-08T08:00:00Z"), java.time.ZoneId.of("Asia/Kathmandu"), 1))
        // Twelve hours of clicks stay inside the strip.
        assertTrue(WeatherMath.scrollMinutes(start, oslo, WeatherMath.MAX_SCROLL_STEPS) + 90 <= NowcastGeometry.STRIP_MINUTES)
    }

    @Test
    fun `labels say now and 90 min at rest, the clock every half hour when scrolled`() {
        val start = t("2026-12-08T13:40:00Z") // 14:40 in Oslo
        assertEquals(listOf(0 to "Now", 90 to "90 min"), NowcastGeometry.labels(start, oslo, scrolled = false))
        val scrolled = NowcastGeometry.labels(start, oslo, scrolled = true)
        assertEquals(listOf(20 to "15:00", 50 to "15:30", 80 to "16:00"), scrolled.take(3))
        // Ticks: every 15 minutes from now at rest, on the quarter hours when scrolled.
        assertEquals(listOf(0, 15, 30), NowcastGeometry.ticks(start, oslo, false).take(3))
        assertEquals(listOf(5, 20, 35), NowcastGeometry.ticks(start, oslo, true).take(3))
        assertTrue(NowcastGeometry.isLongTick(start, oslo, 20, true))
        assertTrue(!NowcastGeometry.isLongTick(start, oslo, 5, true))
    }

    @Test
    fun `wheel scroll stays between now and twelve hours ahead`() {
        assertEquals(ChartScroll(0), ChartScroll().turn(-1))
        assertEquals(ChartScroll(1), ChartScroll().turn(1))
        var s = ChartScroll()
        repeat(100) { s = s.turn(1) }
        assertEquals(WeatherMath.MAX_SCROLL_STEPS, s.steps)
    }
}
