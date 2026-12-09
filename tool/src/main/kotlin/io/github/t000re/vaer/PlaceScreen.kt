package io.github.t000re.vaer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.viewModelScope
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.rememberKeyboardOptions
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextField
import com.thelightphone.sdk.ui.LightTextInputEditor
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Composable
private fun ToolTheme(content: @Composable () -> Unit) {
    val themeColors by LightThemeController.colors.collectAsState()
    LightTheme(colors = themeColors, content = content)
}

/** Top bar with back arrow, content in the 80 px margins, no bottom bar. */
@Composable
private fun SubScreen(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(icon = LightIcons.BACK, onClick = onBack, contentDescription = "Back"),
            center = LightTopBarCenter.Text(title),
        )
        content()
    }
}

/** A tappable place: name, with an optional secondary line. The active one is underlined. */
@Composable
private fun PlaceRow(name: String, detail: String, active: Boolean = false, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 18.dpx()),
    ) {
        LightText(
            text = name,
            variant = LightTextVariant.Copy,
            underline = active,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (detail.isNotBlank()) {
            LightText(text = detail, variant = LightTextVariant.Detail, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** A setting: its name, and below it the value with the shortcut that also changes it. Tap for the next value. */
@Composable
private fun SettingRow(name: String, value: String, shortcut: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(onClick = onClick)
            .padding(vertical = 18.dpx()),
    ) {
        LightText(text = name, variant = LightTextVariant.Copy, maxLines = 1)
        LightText(text = "$value · $shortcut", variant = LightTextVariant.Detail, lighten = true, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ---------- Location: search, current location, recent, settings ----------

class PlaceViewModel(private val repository: WeatherRepository) : LightViewModel<Unit>() {
    val weather: StateFlow<WeatherState> = repository.state

    fun choose(place: Place) {
        repository.choose(place)
    }

    fun useCurrentLocation() {
        repository.useCurrentLocation()
    }

    fun toggleFahrenheit() = repository.setting { it.copy(fahrenheit = !it.fahrenheit) }
    fun toggleFalling() = repository.setting { it.copy(falling = !it.falling) }
    fun toggleFineScroll() = repository.setting { it.copy(fineScroll = !it.fineScroll) }
    fun nextMapMode() = repository.setting { it.copy(mapMode = MapMode.of(it.mapMode).next().name) }
}

/** Opened by tapping the place name on Today. */
class PlaceScreen(sealedActivity: SealedLightActivity) : LightScreen<Unit, PlaceViewModel>(sealedActivity) {

    override val viewModelClass: Class<PlaceViewModel>
        get() = PlaceViewModel::class.java

    override fun createViewModel() = PlaceViewModel(WeatherRepository.get(lightContext.dataStore))

    @Composable
    override fun Content() {
        val state by viewModel.weather.collectAsState()
        val chosen = state.snapshot.chosenPlace

        ToolTheme {
            SubScreen(title = "Location", onBack = { goBack() }) {
                LightScrollView(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 80.dpx()),
                ) {
                    Spacer(Modifier.height(30.dpx()))
                    LightTextField(
                        label = "Search",
                        value = "",
                        placeholder = "Find a place",
                        onClick = ::openSearch,
                    )
                    Spacer(Modifier.height(30.dpx()))
                    PlaceRow(
                        name = "Current location",
                        detail = if (chosen == null) state.snapshot.place?.name.orEmpty() else "GPS",
                        active = chosen == null,
                    ) {
                        viewModel.useCurrentLocation()
                        goBack()
                    }

                    if (state.snapshot.recent.isNotEmpty()) {
                        Spacer(Modifier.height(40.dpx()))
                        LightText(text = "RECENT", variant = LightTextVariant.Detail, lighten = true)
                        state.snapshot.recent.forEach { place ->
                            PlaceRow(
                                name = place.name,
                                detail = place.detail,
                                active = chosen != null && chosen.sameAs(place),
                            ) {
                                viewModel.choose(place)
                                goBack()
                            }
                        }
                    }

                    // The settings, which the screens also change with a tap or double tap.
                    val snapshot = state.snapshot
                    Spacer(Modifier.height(40.dpx()))
                    LightText(text = "SETTINGS", variant = LightTextVariant.Detail, lighten = true)
                    SettingRow("Temperature", if (snapshot.fahrenheit) "°F" else "°C", "double-tap it on Today", viewModel::toggleFahrenheit)
                    SettingRow("Falling rain and snow", if (snapshot.falling) "On" else "Off", "tap the picture on Today", viewModel::toggleFalling)
                    SettingRow("Chart scrolling", if (snapshot.fineScroll) "Hi-fi, 5 min" else "Classic, 15 min", "double-tap the chart", viewModel::toggleFineScroll)
                    SettingRow("Map", MapMode.of(snapshot.mapMode).label, "double-tap the map", viewModel::nextMapMode)

                    // What leaves the phone, as Light's tool guidelines ask; Vær keeps nothing else.
                    Spacer(Modifier.height(60.dpx()))
                    LightText(text = "PRIVACY", variant = LightTextVariant.Detail, lighten = true)
                    Spacer(Modifier.height(16.dpx()))
                    LightText(
                        text = "Your position goes to MET Norway for the weather, and to Kartverket " +
                            "or OpenStreetMap to name the place. What you search for goes to Open-Meteo " +
                            "and Kartverket. The radar map fetches the area around you. " +
                            "Nothing else leaves the phone: no account, no tracking, no ads.",
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                    )

                    // Credits required by the data licences (CC BY 4.0, ODbL), kept off the main screens.
                    Spacer(Modifier.height(60.dpx()))
                    LightText(
                        text = "Weather and Nordic radar: MET Norway (CC BY 4.0)\n" +
                            "European radar: EUMETNET OPERA (CC BY 4.0)\n" +
                            "US radar: NOAA NEXRAD via Iowa Environmental Mesonet\n" +
                            "Places: Kartverket, GeoNames via Open-Meteo,\n© OpenStreetMap contributors\n" +
                            "Map: Natural Earth; towns: GeoNames (CC BY 4.0)",
                        variant = LightTextVariant.Superfine,
                        lighten = true,
                        align = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(40.dpx()))
                }
            }
        }
    }

    private fun openSearch() {
        navigateTo(
            screenFactory = { TextEditorScreen(it, title = "Search") },
            resultCallback = { query ->
                if (query.isNotBlank()) {
                    navigateTo(
                        screenFactory = { SearchResultsScreen(it, query.trim()) },
                        resultCallback = { place ->
                            viewModel.choose(place)
                            goBack()
                        },
                    )
                }
            },
        )
    }
}

// ---------- Search results ----------

class SearchResultsViewModel(
    private val query: String,
    private val api: MetApi = MetApi.shared,
) : LightViewModel<Place>() {

    sealed interface State {
        data object Loading : State
        data class Results(val places: List<Place>) : State
        data class Message(val text: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Loading)
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            _state.value = try {
                val places = api.searchPlaces(query)
                if (places.isEmpty()) State.Message("No places found for “$query”.") else State.Results(places)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                State.Message("Can't search right now.")
            }
        }
    }
}

class SearchResultsScreen(
    sealedActivity: SealedLightActivity,
    private val query: String,
) : LightScreen<Place, SearchResultsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SearchResultsViewModel>
        get() = SearchResultsViewModel::class.java

    override fun createViewModel() = SearchResultsViewModel(query)

    @Composable
    override fun Content() {
        val state by viewModel.state.collectAsState()
        ToolTheme {
            SubScreen(title = query, onBack = { goBack() }) {
                when (val s = state) {
                    SearchResultsViewModel.State.Loading -> Message("Searching…")
                    is SearchResultsViewModel.State.Message -> Message(s.text)
                    is SearchResultsViewModel.State.Results -> LightScrollView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 80.dpx()),
                    ) {
                        s.places.forEach { place -> PlaceRow(place.name, place.detail) { goBack(place) } }
                        Spacer(Modifier.height(40.dpx()))
                    }
                }
            }
        }
    }
}

@Composable
private fun Message(text: String) {
    LightText(
        text = text,
        variant = LightTextVariant.Copy,
        lighten = true,
        align = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 80.dpx(), vertical = 200.dpx()),
    )
}

// ---------- Keyboard (SDK text input editor) ----------

class TextEditorScreen(
    sealedActivity: SealedLightActivity,
    private val title: String,
) : SimpleLightScreen<String>(sealedActivity) {

    @Composable
    override fun Content() {
        val keyboardOptionsFlow = rememberKeyboardOptions()
        val textState = rememberTextFieldState("")
        ToolTheme {
            LightTextInputEditor(
                title = title,
                state = textState,
                keyboardOptionsFlow = keyboardOptionsFlow,
                onSubmit = { goBack(it.toString()) },
                onBack = { goBack(null) },
                submitLabel = "Search",
                submitIcon = LightIcons.SEARCH,
                singleLine = true,
                autoCapitalize = true,
                modifier = Modifier.background(LightThemeTokens.colors.background),
            )
        }
    }
}
