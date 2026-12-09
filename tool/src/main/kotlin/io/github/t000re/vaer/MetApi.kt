package io.github.t000re.vaer

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * MET Norway's open APIs (api.met.no). Terms: identify yourself with a User-Agent that
 * includes contact info, truncate coordinates to 4 decimals, and honour Expires /
 * If-Modified-Since. Data is CC BY 4.0, credited in the UI.
 */
class MetApi(private val client: HttpClient = defaultClient()) {

    /** Result of a conditional GET: new data, or "not modified" with a fresh expiry. */
    sealed interface Fetch<out T> {
        val expires: Instant?

        data class Fresh<T>(val value: T, val lastModified: String?, override val expires: Instant?) : Fetch<T>
        data class NotModified(override val expires: Instant?) : Fetch<Nothing>
    }

    suspend fun locationforecast(lat: Double, lon: Double, ifModifiedSince: String? = null): Fetch<Forecast> =
        conditionalGet("$MET/locationforecast/2.0/complete", lat, lon, ifModifiedSince) { body ->
            parseLocationforecast(body, Instant.now())
        }

    /** Nowcast is Nordic only: elsewhere MET answers 422, which we keep as "no coverage". */
    suspend fun nowcast(lat: Double, lon: Double, ifModifiedSince: String? = null): Fetch<Nowcast> =
        conditionalGet(
            "$MET/nowcast/2.0/complete", lat, lon, ifModifiedSince,
            outsideArea = { Nowcast(Instant.now().epochSecond, emptyList(), RadarCoverage.NOT_AVAILABLE, Instant.now().epochSecond) },
        ) { body -> parseNowcast(body, Instant.now()) }

    /**
     * A name for where the phone is: the municipality from Kartverket in Norway ("Stavanger"),
     * else the town or city from OpenStreetMap Nominatim. Null if neither knows.
     */
    suspend fun placeName(lat: Double, lon: Double): String? {
        val response = client.get(KOMMUNEINFO) {
            parameter("nord", lat.truncated())
            parameter("ost", lon.truncated())
            parameter("koordsys", 4258)
        }
        if (response.status == HttpStatusCode.OK) {
            val obj = json.parseToJsonElement(response.bodyAsText()) as? JsonObject
            obj?.string("kommunenavn")?.let { return it }
        }
        // Outside Norway. Nominatim allows occasional lookups like this (at most one a second).
        val world = client.get(NOMINATIM_REVERSE) {
            parameter("format", "jsonv2")
            parameter("lat", lat.truncated())
            parameter("lon", lon.truncated())
            parameter("zoom", 10)
            parameter("accept-language", "en")
        }
        if (world.status != HttpStatusCode.OK) return null
        return parseReverse(world.bodyAsText())
    }

    /**
     * Places matching [query] anywhere: Open-Meteo's geocoder (GeoNames, worldwide, biggest
     * first) followed by Kartverket's place names (Norway, down to farms and peaks), with
     * near-duplicates removed. Fails only if both sources fail.
     */
    suspend fun searchPlaces(query: String): List<Place> = coroutineScope {
        val world = async { attempt { searchWorld(query) } }
        val norway = async { attempt { searchNorway(query) } }
        val results = listOf(world.await(), norway.await())
        if (results.all { it.isFailure }) throw results.first().exceptionOrNull()!!
        val hits = world.await().getOrDefault(emptyList()) +
            norway.await().getOrDefault(emptyList()).map { SearchRanking.Hit(it, population = null, norwegian = true) }
        distinctPlaces(SearchRanking.rank(query, hits))
    }

    /**
     * Open-Meteo in several languages at once, merged by GeoNames id: it only matches names in
     * the language asked for, so "Roma" in English finds Roma in Texas but not Rome, while
     * Norwegian or Italian does. If nothing starts with the query, it is probably misspelt:
     * then the 100 biggest places starting with a few spellings of its first letters are
     * fetched and those within a letter or two of the query kept (see [SearchRanking]).
     */
    private suspend fun searchWorld(query: String): List<SearchRanking.Hit> = coroutineScope {
        val byLanguage = SEARCH_LANGUAGES.map { language -> async { attempt { openMeteoSearch(query, language, 10) } } }
            .map { it.await() }
        if (byLanguage.all { it.isFailure }) throw byLanguage.first().exceptionOrNull()!!
        // The same place by id from each language, under every name it got (Munich, München).
        val hits = LinkedHashMap<Long, SearchRanking.Hit>()
        for (result in byLanguage) for ((id, hit) in result.getOrDefault(emptyList())) {
            hits[id] = hits[id]?.let { it.copy(names = it.names + hit.place.name) } ?: hit
        }
        for ((id, hit) in hits) hits[id] = hit.copy(place = hit.place.copy(name = SearchRanking.bestName(query, hit.names)))
        if (SearchRanking.needsSpellingHelp(query, hits.values)) {
            val guesses = SearchRanking.prefixVariants(query).map { prefix -> async { attempt { openMeteoSearch(prefix, "en", 100) } } }
            for (guess in guesses) for ((id, hit) in guess.await().getOrDefault(emptyList())) {
                if (SearchRanking.closeSpelling(query, hit.place.name)) hits.putIfAbsent(id, hit)
            }
        }
        hits.values.toList()
    }

    private suspend fun openMeteoSearch(name: String, language: String, count: Int): List<Pair<Long, SearchRanking.Hit>> {
        val response = client.get(OPEN_METEO_SEARCH) {
            parameter("name", name)
            parameter("count", count)
            parameter("language", language)
            parameter("format", "json")
        }
        check(response.status == HttpStatusCode.OK) { "Open-Meteo ${response.status.value}" }
        return parseOpenMeteoHits(response.bodyAsText())
    }

    private suspend fun searchNorway(query: String): List<Place> {
        val response = client.get(STEDSNAVN) {
            parameter("sok", query)
            parameter("fuzzy", true)
            parameter("utkoordsys", 4258)
            parameter("treffPerSide", 25)
            parameter("side", 1)
        }
        check(response.status == HttpStatusCode.OK) { "Kartverket ${response.status.value}" }
        return parsePlaceSearch(response.bodyAsText())
    }

    /** Like runCatching, but lets cancellation through. */
    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private suspend fun <T> conditionalGet(
        url: String,
        lat: Double,
        lon: Double,
        ifModifiedSince: String?,
        outsideArea: (() -> T)? = null,
        parse: (String) -> T,
    ): Fetch<T> {
        val response = client.get(url) {
            parameter("lat", lat.truncated())
            parameter("lon", lon.truncated())
            if (ifModifiedSince != null) header(HttpHeaders.IfModifiedSince, ifModifiedSince)
        }
        val expires = response.httpDate(HttpHeaders.Expires)
        return when (response.status) {
            HttpStatusCode.NotModified -> Fetch.NotModified(expires)
            HttpStatusCode.OK -> Fetch.Fresh(parse(response.bodyAsText()), response.headers[HttpHeaders.LastModified], expires)
            HttpStatusCode.UnprocessableEntity ->
                if (outsideArea != null) Fetch.Fresh(outsideArea(), null, expires) else error("MET 422 for $url")
            else -> error("MET ${response.status.value} for $url")
        }
    }

    companion object {
        /**
         * MET (and Nominatim) want a User-Agent with the app's name and a way to contact its
         * maker: the public repo, where issues can be filed. No e-mail address in the app.
         */
        const val CONTACT = "https://github.com/t000re/light-vaer"
        const val USER_AGENT = "io.github.t000re.vaer ($CONTACT)"

        private const val MET = "https://api.met.no/weatherapi"
        private const val KOMMUNEINFO = "https://api.kartverket.no/kommuneinfo/v1/punkt"
        private const val STEDSNAVN = "https://api.kartverket.no/stedsnavn/v1/navn"
        private const val OPEN_METEO_SEARCH = "https://geocoding-api.open-meteo.com/v1/search"
        /** English first (its names are shown when a place comes back in several), then the names people type. */
        private val SEARCH_LANGUAGES = listOf("en", "nb", "de", "it", "fr", "es")
        private const val NOMINATIM_REVERSE = "https://nominatim.openstreetmap.org/reverse"
        private const val NORWAY_ZONE = "Europe/Oslo"
        private const val MAX_PLACES = 12

        val shared by lazy { MetApi() }

        internal val json = Json { ignoreUnknownKeys = true }

        /**
         * The radar passes shorter timeouts, so a server that accepts connections but never
         * answers (thredds.met.no on 2026-12-09) hands over to OPERA quickly.
         */
        fun defaultClient(connectTimeoutMillis: Long = 10_000, socketTimeoutMillis: Long = 10_000) = HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                this.connectTimeoutMillis = connectTimeoutMillis
                this.socketTimeoutMillis = socketTimeoutMillis
            }
            defaultRequest { header(HttpHeaders.UserAgent, USER_AGENT) }
            expectSuccess = false
        }

        /** MET asks for at most 4 decimals; it also makes the CDN cache hit more often. */
        fun Double.truncated(): String = String.format(Locale.US, "%.4f", this)

        fun parseLocationforecast(body: String, fetchedAt: Instant): Forecast {
            val series = json.parseToJsonElement(body).jsonObject["properties"]!!.jsonObject["timeseries"]!!.jsonArray
            val steps = series.map { entry ->
                val e = entry.jsonObject
                val data = e["data"]!!.jsonObject
                val instant = data.obj("instant")?.obj("details")
                val next1 = data.obj("next_1_hours")
                val next6 = data.obj("next_6_hours")
                ForecastStep(
                    epochSeconds = Instant.parse(e.string("time")!!).epochSecond,
                    temperature = instant?.double("air_temperature"),
                    feelsLike = instant?.double("apparent_air_temperature"),
                    windSpeed = instant?.double("wind_speed"),
                    windFrom = instant?.double("wind_from_direction"),
                    precipitation1h = next1?.obj("details")?.double("precipitation_amount"),
                    precipitation6h = next6?.obj("details")?.double("precipitation_amount"),
                    temperatureMax6h = next6?.obj("details")?.double("air_temperature_max"),
                    symbol1h = next1?.obj("summary")?.string("symbol_code"),
                    symbol6h = next6?.obj("summary")?.string("symbol_code"),
                )
            }
            return Forecast(steps = steps, fetchedAtEpochSeconds = fetchedAt.epochSecond)
        }

        /** Kartverket stedsnavn: every match, in its order. */
        fun parsePlaceSearch(body: String): List<Place> {
            val names = json.parseToJsonElement(body).jsonObject["navn"]?.jsonArray ?: return emptyList()
            return names.mapNotNull { element ->
                val n = element as? JsonObject ?: return@mapNotNull null
                val point = n.obj("representasjonspunkt") ?: return@mapNotNull null
                val lat = point.double("nord") ?: return@mapNotNull null
                val lon = point.double("øst") ?: return@mapNotNull null
                val name = n.string("skrivemåte") ?: return@mapNotNull null
                val municipality = n["kommuner"]?.jsonArray?.firstOrNull()?.let { (it as? JsonObject)?.string("kommunenavn") }
                val type = n.string("navneobjekttype")
                val detail = listOfNotNull(type, municipality?.takeIf { it != name || type != "Kommune" }).joinToString(", ")
                Place(lat, lon, name, detail, NORWAY_ZONE)
            }
        }

        /** Open-Meteo geocoding: "Bergen" → Bergen, "Vestland, Norway", Europe/Oslo. */
        fun parseOpenMeteoSearch(body: String): List<Place> = parseOpenMeteoHits(body).map { it.second.place }

        /**
         * Open-Meteo geocoding with each result's GeoNames id and population. The country is
         * given in English from its code, whatever language was asked for ("Italia" → Italy).
         */
        fun parseOpenMeteoHits(body: String): List<Pair<Long, SearchRanking.Hit>> {
            val results = json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return emptyList()
            return results.mapNotNull { element ->
                val r = element as? JsonObject ?: return@mapNotNull null
                val name = r.string("name") ?: return@mapNotNull null
                val lat = r.double("latitude") ?: return@mapNotNull null
                val lon = r.double("longitude") ?: return@mapNotNull null
                val country = r.string("country_code")
                    ?.let { Locale("", it).getDisplayCountry(Locale.ENGLISH).takeIf { c -> c.isNotBlank() && c != it } }
                    ?: r.string("country")
                val detail = listOfNotNull(r.string("admin1")?.takeIf { it != name }, country).joinToString(", ")
                val id = r.double("id")?.toLong() ?: (lat * 1e6).toLong() * 1000 + (lon * 1e3).toLong()
                id to SearchRanking.Hit(Place(lat, lon, name, detail, r.string("timezone")), r.double("population")?.toLong(), names = listOf(name))
            }
        }

        /** Nominatim reverse: the most useful "where am I" name in its address. */
        fun parseReverse(body: String): String? {
            val obj = json.parseToJsonElement(body) as? JsonObject ?: return null
            val address = obj.obj("address")
            return listOf("city", "town", "village", "municipality", "hamlet", "suburb", "county")
                .firstNotNullOfOrNull { address?.string(it) }
                ?: obj.string("name")?.takeIf { it.isNotBlank() }
        }

        /** Places named exactly [query] before prefix matches ("Sola" before "Solapur"), else in order. */
        fun exactFirst(query: String, places: List<Place>): List<Place> =
            places.sortedBy { if (it.name.equals(query.trim(), ignoreCase = true)) 0 else 1 }

        /** "Sola" the village, municipality, airport … are the same weather: keep the first. */
        fun distinctPlaces(places: List<Place>, max: Int = MAX_PLACES): List<Place> {
            val kept = mutableListOf<Place>()
            for (p in places) {
                val duplicate = kept.any { k ->
                    k.name.equals(p.name, ignoreCase = true) &&
                        WeatherRepository.distanceKm(k.coordinates(), p.coordinates()) < 5.0
                }
                if (!duplicate) kept += p
                if (kept.size == max) break
            }
            return kept
        }

        fun parseNowcast(body: String, fetchedAt: Instant): Nowcast {
            val properties = json.parseToJsonElement(body).jsonObject["properties"]!!.jsonObject
            val coverage = when (properties.obj("meta")?.string("radar_coverage")) {
                "ok" -> RadarCoverage.OK
                "temporarily unavailable" -> RadarCoverage.TEMPORARILY_UNAVAILABLE
                else -> RadarCoverage.NOT_AVAILABLE
            }
            val series = properties["timeseries"]?.jsonArray.orEmpty().map { it.jsonObject }
            val start = series.firstOrNull()?.string("time")?.let { Instant.parse(it).epochSecond } ?: fetchedAt.epochSecond
            val rates = series.map { e ->
                e.obj("data")?.obj("instant")?.obj("details")?.double("precipitation_rate") ?: 0.0
            }
            return Nowcast(
                startEpochSeconds = start,
                rates = rates,
                coverage = if (rates.isEmpty()) RadarCoverage.NOT_AVAILABLE else coverage,
                fetchedAtEpochSeconds = fetchedAt.epochSecond,
            )
        }

        private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
        private fun JsonObject.double(key: String): Double? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull
        private fun JsonObject.string(key: String): String? = (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNullSafe()
        private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? = if (isString) content else null

        private fun HttpResponse.httpDate(name: String): Instant? = headers[name]?.let {
            runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
        }
    }
}
