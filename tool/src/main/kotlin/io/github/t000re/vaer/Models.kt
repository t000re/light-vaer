package io.github.t000re.vaer

import kotlinx.serialization.Serializable

@Serializable
data class Place(
    val latitude: Double,
    val longitude: Double,
    val name: String,
    /** Secondary line in lists, e.g. "Tettsted, Sola" or "Vestland, Norway". */
    val detail: String = "",
    /** IANA time zone of the place, e.g. "Europe/Oslo"; null means the phone's own. */
    val timeZone: String? = null,
)

/**
 * One step of MET Locationforecast, reduced to what the tool shows. Hourly for the first
 * ~2.5 days, then every 6 hours.
 */
@Serializable
data class ForecastStep(
    val epochSeconds: Long,
    val temperature: Double?,
    val feelsLike: Double? = null,
    val windSpeed: Double?,
    /** Where the wind comes from, degrees clockwise from north (270 is a westerly). */
    val windFrom: Double? = null,
    val precipitation1h: Double? = null,
    val precipitation6h: Double? = null,
    val temperatureMax6h: Double? = null,
    val symbol1h: String? = null,
    val symbol6h: String? = null,
)

@Serializable
data class Forecast(
    val steps: List<ForecastStep>,
    val fetchedAtEpochSeconds: Long,
)

enum class RadarCoverage { OK, TEMPORARILY_UNAVAILABLE, NOT_AVAILABLE }

/** Where a nowcast comes from: MET's own (Nordic), or observed scans moved along (see [ObservedNowcast]). */
enum class NowcastSource { MET, OPERA, NEXRAD }

/** The next 90 minutes: precipitation rate (mm/h) every 5 minutes. */
@Serializable
data class Nowcast(
    val startEpochSeconds: Long,
    val rates: List<Double>,
    val coverage: RadarCoverage,
    val fetchedAtEpochSeconds: Long,
    val source: NowcastSource = NowcastSource.MET,
)

/** Everything kept between launches, so the tool can show the last data offline. */
@Serializable
data class Snapshot(
    val place: Place? = null,
    val forecast: Forecast? = null,
    val nowcast: Nowcast? = null,
    /** Where [forecast] was fetched for (and [nowcast], when [nowcastPlace] is null: older snapshots). */
    val forecastPlace: Coordinates? = null,
    /** Where [nowcast] was fetched for. */
    val nowcastPlace: Coordinates? = null,
    /** A place picked by the user; null means follow GPS. */
    val chosenPlace: Place? = null,
    /** Places picked from search, newest first. */
    val recent: List<Place> = emptyList(),
    /** Settings: temperatures in °F (double-tap the temperature on Today). */
    val fahrenheit: Boolean = false,
    /** Settings: rain or snow falling over Today (tap the illustration). */
    val falling: Boolean = false,
    /** Settings: the map's mode, a [MapMode] name (double-tap the map). */
    val mapMode: String = "CLASSIC",
    /** Settings: hi-fi scrolling of Today's chart, 5 minutes a click and gliding (double-tap the chart). */
    val fineScroll: Boolean = false,
) {
    /**
     * The forecast, if it is for [place]. Right after a new place is chosen the stored data
     * is still the old place's; the screens show nothing rather than that under the new name.
     */
    val forecastHere: Forecast? get() = forecast?.takeIf { isHere(forecastPlace) }

    /** The nowcast, if it is for [place] (see [forecastHere]). */
    val nowcastHere: Nowcast? get() = nowcast?.takeIf { isHere(nowcastPlace ?: forecastPlace) }

    private fun isHere(at: Coordinates?): Boolean =
        place != null && at != null && WeatherRepository.distanceKm(place, at) < SHOWN_PLACE_KM

    companion object {
        /** Data fetched this close to the place shown is shown for it (GPS drifts, people walk). */
        const val SHOWN_PLACE_KM = 10.0
    }
}
