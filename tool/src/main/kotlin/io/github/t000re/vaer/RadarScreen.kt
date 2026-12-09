package io.github.t000re.vaer

import android.animation.ValueAnimator
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.snapshotFlow
import android.graphics.Bitmap
import kotlinx.coroutines.flow.conflate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.map
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.random.Random

class RadarViewModel(repository: WeatherRepository) : WeatherViewModel<Destination>(repository) {
    val radar: StateFlow<RadarState> = RadarRepository.state

    /** Selected time in minutes from the start of the timeline, 0 … 180; 90 is "now". */
    private val _minute = MutableStateFlow(NOW_MINUTE)
    val minute: StateFlow<Int> = _minute.asStateFlow()

    private val _playing = MutableStateFlow(false)
    val playing: StateFlow<Boolean> = _playing.asStateFlow()
    private var playJob: Job? = null

    /** How the map shows the rain; double tap cycles through them. A setting, kept between launches. */
    private val currentMode: MapMode get() = MapMode.of(weather.value.snapshot.mapMode)

    /** The mode's name, shown for a moment after a double tap, then null. */
    private val _modeNotice = MutableStateFlow<String?>(null)
    val modeNotice: StateFlow<String?> = _modeNotice.asStateFlow()
    private var noticeJob: Job? = null

    /**
     * The earliest minute with radar to show: the first frame that has data. The timeline
     * doesn't go further back than that, so it never lands on an empty map before the data
     * starts (a scan missing at MET, or the older frames still loading).
     */
    private val firstMinute: Int
        get() = RadarRepository.state.value.frames.indexOfFirst { it.levels != null }.coerceAtLeast(0) * RadarMap.STEP_MINUTES

    /** Minutes per wheel click and slider step: 5, or 1 in hi-fi. */
    private val stepMinutes: Int get() = if (currentMode == MapMode.HIFI) 1 else RadarMap.STEP_MINUTES

    /**
     * The phone's scroll wheel scrubs the timeline one step per click (5 minutes, or 1 in
     * hi-fi): down is later, up is earlier. Like the slider, it pauses playback.
     */
    override val usesWheel = true

    override fun onWheel(step: Int): Boolean {
        // Pause first: stopping smooth playback rounds to a 5-minute frame, and the step goes from there.
        pause()
        select(_minute.value + step * stepMinutes)
        return true
    }

    /**
     * A horizontal drag on the map moves the time, [steps] of the mode's step (5 or 1 minutes);
     * like the wheel, it pauses playback.
     */
    fun scrub(steps: Int) {
        pause()
        select(_minute.value + steps * stepMinutes)
    }

    /** Choosing a time takes over from playback. */
    fun select(minute: Int) {
        pause()
        _minute.value = minute.coerceIn(minOf(firstMinute, NOW_MINUTE), LAST_MINUTE)
    }

    /** Tap on the map: play from where the slider is (from −90 if it's at the end), tap again to pause. */
    fun togglePlay() = if (_playing.value) pause() else play()

    /**
     * Double tap: the next mode. Classic and hi-fi step by 5 and 1 minutes, so leaving hi-fi
     * rounds the time to its 5-minute step; so does classic playback. Playback carries on.
     */
    fun cycleMode() {
        val next = currentMode.next()
        repository.setting { it.copy(mapMode = next.name) }
        if (next == MapMode.CLASSIC) _minute.value = roundToStep(_minute.value)
        if (_playing.value) play(next)
        noticeJob?.cancel()
        _modeNotice.value = next.label
        noticeJob = viewModelScope.launch {
            delay(NOTICE_MS)
            _modeNotice.value = null
        }
    }

    /** [first]: the mode for the first frame, before a just-changed setting has been stored. */
    private fun play(first: MapMode? = null) {
        playJob?.cancel()
        var pending = first
        _playing.value = true
        playJob = viewModelScope.launch {
            if (_minute.value >= LAST_MINUTE) _minute.value = minOf(firstMinute, NOW_MINUTE)
            while (isActive) {
                val classic = (pending ?: currentMode) == MapMode.CLASSIC
                pending = null
                delay(if (classic) CLASSIC_STEP_MS else PLAY_FRAME_MS)
                if (_minute.value >= LAST_MINUTE) {
                    // Hold the last frame a moment, then loop until paused or the screen goes away.
                    delay(PLAY_HOLD_MS)
                    _minute.value = minOf(firstMinute, NOW_MINUTE)
                } else {
                    _minute.value = (_minute.value + if (classic) RadarMap.STEP_MINUTES else 1).coerceAtMost(LAST_MINUTE)
                }
            }
        }
    }

    /** Stopping smooth lo-fi lands on the nearest 5-minute frame, where the wheel and slider step. */
    private fun pause() {
        playJob?.cancel()
        playJob = null
        if (_playing.value && currentMode != MapMode.HIFI) _minute.value = roundToStep(_minute.value)
        _playing.value = false
    }

    private fun roundToStep(minute: Int) = Math.round(minute / RadarMap.STEP_MINUTES.toFloat()) * RadarMap.STEP_MINUTES

    override fun onScreenShow(screen: SimpleLightScreen<Destination>) {
        pause()
        _minute.value = NOW_MINUTE // always open on "now", standing still
        super.onScreenShow(screen)
    }

    override fun onScreenHide(screen: SimpleLightScreen<Destination>) {
        pause()
        super.onScreenHide(screen)
    }

    override fun onAppPause() {
        pause()
        super.onAppPause()
    }

    companion object {
        const val NOW_MINUTE = RadarMap.STEPS_EACH_WAY * RadarMap.STEP_MINUTES
        const val LAST_MINUTE = 2 * NOW_MINUTE
        const val CLASSIC_STEP_MS = 400L // a 5-minute frame each: 37 steps ≈ 15 s for the full ±90 min
        const val PLAY_FRAME_MS = 67L // smooth and hi-fi: 15 frames a second, a minute each, 181 minutes ≈ 12 s
        const val NOTICE_MS = 1_500L
        const val PLAY_HOLD_MS = 1_000L
    }

    override suspend fun whileVisible() = RadarRepository.refreshWhileVisible(
        repository.state.map { s ->
            s.snapshot.place?.let {
                RadarTarget(
                    extent = MapExtent.around(it.latitude, it.longitude),
                    // Until the nowcast is in, assume MET covers the place if its grid does.
                    metNowcast = s.snapshot.nowcastHere?.let { n -> n.source == NowcastSource.MET && n.coverage != RadarCoverage.NOT_AVAILABLE } ?: true,
                )
            }
        },
    )
}

class RadarScreen(sealedActivity: SealedLightActivity) : LightScreen<Destination, RadarViewModel>(sealedActivity) {

    override val viewModelClass: Class<RadarViewModel>
        get() = RadarViewModel::class.java

    override fun createViewModel(): RadarViewModel {
        val context = lightContext
        Land.install { context.readAsset(Land.ASSET) }
        return RadarViewModel(WeatherRepository.get(context.dataStore))
    }

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val weather by viewModel.weather.collectAsState()
        val radar by viewModel.radar.collectAsState()
        val minute by viewModel.minute.collectAsState()
        val playing by viewModel.playing.collectAsState()
        val mode = MapMode.of(weather.snapshot.mapMode)
        val modeNotice by viewModel.modeNotice.collectAsState()
        val hiFi = mode == MapMode.HIFI
        val zone = viewModel.zone

        LightTheme(colors = themeColors) {
            val start = radar.frames.firstOrNull()?.time
            YrScaffold(
                title = weather.snapshot.place?.name.orEmpty(),
                // The map's time under the place, as on Today: "Now", or the clock time shown.
                subtitle = when {
                    start == null || !radar.covered -> null
                    minute == RadarViewModel.NOW_MINUTE -> "Now"
                    else -> clock(start.plusSeconds(minute * 60L), zone)
                },
                barCenter = if (radar.covered && start != null) {
                    { TimeLine(minute, firstMinute = minOf(radar.frames.indexOfFirst { it.levels != null }.coerceAtLeast(0) * RadarMap.STEP_MINUTES, RadarViewModel.NOW_MINUTE)) }
                } else null,
                current = Destination.MAP,
                onNavigate = { goBack(it.takeIf { d -> d != Destination.TODAY }) },
                onTitleClick = { navigateTo(::PlaceScreen) },
            ) {
                val extent = radar.extent
                val place = weather.snapshot.place
                // Outside MET's, OPERA's and NEXRAD's reach, or where no radar of theirs looks.
                if (!radar.covered) {
                    NoRadar()
                } else if (extent != null) Box(modifier = Modifier.fillMaxSize()) {
                    RadarMapView(
                        extent = extent,
                        frames = radar.frames,
                        minute = minute,
                        hiFi = hiFi,
                        place = place,
                        playing = playing,
                        onTap = viewModel::togglePlay,
                        onDoubleTap = viewModel::cycleMode,
                        onScrub = viewModel::scrub,
                    )
                    MapNotice(
                        when {
                            radar.frames.isEmpty() && radar.failed -> "No radar data right now"
                            radar.frames.isEmpty() -> "Updating…"
                            else -> modeNotice
                        },
                    )
                }
            }
        }
    }
}

/**
 * The map's three ways of showing rain, in the order a double tap goes through them:
 * - [CLASSIC]: lo-fi dots (five classes, Bayer 4×4), playing a 5-minute frame every 0.4 s;
 * - [SMOOTH]: the same dots, playing a minute a frame at 15 frames a second, each minute
 *   blended from the 5-minute frames around it;
 * - [HIFI]: the graded halftone, a minute a frame at 15 a second; the wheel steps a minute.
 */
enum class MapMode(val label: String) {
    CLASSIC("Classic"), SMOOTH("Smooth"), HIFI("Hi-fi");

    fun next(): MapMode = entries[(ordinal + 1) % entries.size]

    companion object {
        /** From a stored name; Classic for anything unknown. */
        fun of(name: String): MapMode = entries.firstOrNull { it.name == name } ?: CLASSIC
    }
}

/**
 * Map, 1080 × 720 from the top of the content area, edge to edge, built from 6 px cells.
 * Layers from the bottom: graticule, rain (4 px dots, Bayer 4×4), a black halo around the
 * coast that clears the rain there, the coast cells (grey 4 px dots), then the place.
 * The rain is for [minute], blended from the 5-minute [frames], so playback can go a minute
 * a frame; in [hiFi] it is the graded halftone of [RadarHiFi] instead of the Bayer dots.
 * Tap plays or pauses, double tap switches mode.
 */
@Composable
private fun RadarMapView(
    extent: MapExtent,
    frames: List<RadarFrame>,
    minute: Int,
    hiFi: Boolean,
    place: Place?,
    playing: Boolean,
    onTap: () -> Unit,
    onDoubleTap: () -> Unit,
    onScrub: (Int) -> Unit,
) {
    val colors = LightThemeTokens.colors
    // Coast, halo and graticule hold still; recomputed only when the map moves.
    var fixed by remember { mutableStateOf<FixedLayers?>(null) }
    LaunchedEffect(extent, place?.name) {
        fixed = withContext(Dispatchers.Default) {
            val coast = Land.coast(extent, RadarMap.COLS, RadarMap.ROWS)
            val roadMask = Land.roads(extent, RadarMap.COLS, RadarMap.ROWS)
            val riverMask = Land.rivers(extent, RadarMap.COLS, RadarMap.ROWS)
            FixedLayers(
                graticule = graticulePath(extent),
                // Every other cell along the line: a sparse dotted border, unlike the dense coast.
                borders = Land.borders(extent, RadarMap.COLS, RadarMap.ROWS).toPath(1f, inset = 0f),
                // Roads and rivers are unbroken lines of small dots; built-up areas a sparse outline.
                roads = roadMask.toPath(1f, inset = 2f, dotSize = 2f),
                rivers = riverMask.toPath(1f, inset = 2f, dotSize = 2f),
                // A dark square under each road and river dot: invisible on black, a darker line through rain.
                cuts = DotMask(RadarMap.COLS, RadarMap.ROWS).or(roadMask).or(riverMask).toPath(1f, inset = 1f, dotSize = 4f),
                urban = Land.urban(extent, RadarMap.COLS, RadarMap.ROWS, spacing = 3.0).toPath(1f, inset = 2f, dotSize = 2f),
                // Each coast cell and its eight neighbours, 7 × 7 px from one px above-left of
                // the corner, so the gaps between dots are covered too.
                halo = coast.dilate().toPath(1f, inset = -1f, dotSize = 7f),
                rainScale = coastRoom(coast),
                coast = coast.toPath(1f, inset = 0f),
                towns = townMarks(extent, place),
                townDots = townDots(extent, place),
            )
        }
    }

    // Animates only while the timeline plays: lo-fi's dither shifts every 0.2 s. Otherwise phase 0.
    var phase by remember { mutableIntStateOf(0) }
    val motion = remember { ValueAnimator.areAnimatorsEnabled() }
    LaunchedEffect(motion, playing) {
        phase = 0
        if (!motion || !playing) return@LaunchedEffect
        while (true) {
            delay(FLICKER_INTERVAL_MS)
            phase = (phase + 1) % Dither.RADAR_FRAMES.size
        }
    }

    // The rain, both modes: one bitmap per shown minute (blended from the 5-minute frames),
    // drawn off the main thread into two buffers in turn (one on screen, one being drawn).
    // Minutes that come faster than they draw are skipped.
    var rainImage by remember { mutableStateOf<ImageBitmap?>(null) }
    val latestFrames by rememberUpdatedState(frames)
    val latestMinute by rememberUpdatedState(minute)
    val latestPhase by rememberUpdatedState(phase)
    val latestScale by rememberUpdatedState(fixed?.rainScale)
    val rainColor = colors.content.toArgb()
    LaunchedEffect(hiFi) {
        rainImage = null
        val buffers = Array(2) { Bitmap.createBitmap(RadarHiFi.WIDTH, RadarHiFi.HEIGHT, Bitmap.Config.ARGB_8888) }
        val pixels = IntArray(RadarHiFi.WIDTH * RadarHiFi.HEIGHT)
        val blend = FloatArray(RadarMap.COLS * RadarMap.ROWS)
        var next = 0
        snapshotFlow { RainInput(latestFrames, latestMinute, latestPhase, latestScale) }.conflate().collect { (list, m, p, roomScale) ->
            val image = withContext(Dispatchers.Default) {
                val shown = RadarHiFi.levelsAt(list.map { it.levels }, m, blend) ?: return@withContext null
                if (hiFi) RadarHiFi.render(shown, pixels, rainColor, roomScale) else RadarLoFi.render(shown, pixels, rainColor, p)
                buffers[next].setPixels(pixels, 0, RadarHiFi.WIDTH, 0, 0, RadarHiFi.WIDTH, RadarHiFi.HEIGHT)
                buffers[next].asImageBitmap()
            }
            rainImage = image
            next = 1 - next
        }
    }

    var mapSize by remember { mutableStateOf(IntSize.Zero) }
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)
    val currentOnScrub by rememberUpdatedState(onScrub)
    val stepMinutes = if (hiFi) 1 else RadarMap.STEP_MINUTES
    val currentStep by rememberUpdatedState(stepMinutes)
    Box(
        modifier = Modifier
            .size(RadarMap.WIDTH.dpx(), RadarMap.HEIGHT.dpx())
            .clipToBounds()
            .onSizeChanged { mapSize = it }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { currentOnDoubleTap() }, onTap = { currentOnTap() }) }
            .pointerInput(Unit) {
                // Drag sideways to move in time: the screen's width is the whole ±90 min, as the slider was.
                var carried = 0f
                detectHorizontalDragGestures(onDragStart = { carried = 0f }) { change, dx ->
                    change.consume()
                    carried += dx / size.width * SCRUB_MINUTES_PER_WIDTH / currentStep
                    val steps = carried.toInt()
                    if (steps != 0) {
                        carried -= steps
                        currentOnScrub(steps)
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            scale(size.width / RadarMap.WIDTH, pivot = Offset.Zero) {
                val layers = fixed
                layers?.let {
                    // Not in hi-fi: under the dense halftone it shows through the gaps as a bright seam.
                    if (!hiFi) drawPath(it.graticule, colors.contentSecondary.copy(alpha = GRATICULE_ALPHA), style = Stroke(width = 1f))
                    drawPath(it.borders, colors.contentSecondary.copy(alpha = BORDER_ALPHA))
                    drawPath(it.urban, colors.contentSecondary.copy(alpha = URBAN_ALPHA))
                }
                rainImage?.let {
                    drawImage(it, dstSize = IntSize(RadarHiFi.WIDTH, RadarHiFi.HEIGHT), filterQuality = FilterQuality.None)
                }
                if (layers != null) {
                    // Over the rain, faintly: a dark cut, then the grey dot. On black only the grey shows;
                    // through rain, even solid rain, a darker line.
                    drawPath(layers.cuts, Color.Black.copy(alpha = CUT_ALPHA))
                    drawPath(layers.roads, colors.contentSecondary.copy(alpha = ROAD_ALPHA))
                    drawPath(layers.rivers, colors.contentSecondary.copy(alpha = RIVER_ALPHA))
                    // Hi-fi makes the coast's room in the rain itself (coastRoom), in whole dots.
                    if (!hiFi) drawPath(layers.halo, Color.Black)
                    drawPath(layers.coast, colors.contentSecondary.copy(alpha = COAST_ALPHA))
                    for (p in layers.townDots) {
                        // 2 px, half the rain's dot, on a black square: never mistaken for drizzle.
                        drawRect(Color.Black, Offset(p.x - 4f, p.y - 4f), Size(8f, 8f))
                        drawRect(colors.contentSecondary.copy(alpha = TOWN_DOT_ALPHA), Offset(p.x - 1f, p.y - 1f), Size(2f, 2f))
                    }
                    for (town in layers.towns) {
                        val p = Offset(town.x, town.y)
                        drawCircle(Color.Black, radius = 10f, center = p)
                        drawCircle(colors.contentSecondary, radius = 6f, center = p)
                    }
                }

                if (place != null && extent.contains(place.latitude, place.longitude)) {
                    val p = Offset(extent.x(place.longitude), extent.y(place.latitude))
                    drawCircle(Color.Black, radius = 14f, center = p)
                    drawCircle(colors.content, radius = 9f, center = p)
                }
            }
        }

        if (mapSize.width > 0) fixed?.towns?.forEach { TownLabel(it) }
        if (place != null && extent.contains(place.latitude, place.longitude) && mapSize.width > 0) {
            PlaceLabel(place, extent)
        }
    }
}

/** Town name in grey in a black pill, beside its dot. */
@Composable
private fun BoxScope.TownLabel(town: TownMark) {
    val width = labelWidth(town.name)
    LightText(
        text = town.name,
        variant = LightTextVariant.Superfine,
        lighten = true,
        maxLines = 1,
        modifier = Modifier
            .offset(x = (if (town.labelLeft) town.x - 14f - width else town.x + 12f).dpx(), y = (town.y - 24f).dpx())
            .background(Color.Black, RoundedCornerShape(24.dpx()))
            .padding(horizontal = 10.dpx(), vertical = 2.dpx()),
    )
}

/** Place name in a black pill, just right of the position dot. */
@Composable
private fun BoxScope.PlaceLabel(place: Place, extent: MapExtent) {
    val x = extent.x(place.longitude)
    val y = extent.y(place.latitude)
    LightText(
        text = place.name,
        variant = LightTextVariant.Superfine,
        maxLines = 1,
        modifier = Modifier
            .offset(x = (x + 18f).dpx(), y = (y - 24f).dpx())
            .background(Color.Black, RoundedCornerShape(24.dpx()))
            .padding(horizontal = 10.dpx(), vertical = 2.dpx()),
    )
}


/**
 * Minimal slider: 2 px track across the 920 px content width (y = 970), white progress,
 * 24 px knob, clock time centred above the knob. Tap or drag anywhere in the band; it moves
 * in steps of [stepMinutes] and reports the minute.
 */
/** MET's radar covers the Nordic countries; elsewhere there is nothing to show. */
@Composable
private fun NoRadar() {
    LightText(
        text = "No radar coverage here",
        variant = LightTextVariant.Copy,
        lighten = true,
        align = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 80.dpx())
            .offset(y = contentY(480)),
    )
}

private class FixedLayers(
    val graticule: Path,
    val borders: Path,
    val roads: Path,
    val rivers: Path,
    val cuts: Path,
    val urban: Path,
    val halo: Path,
    val coast: Path,
    val towns: List<TownMark>,
    val townDots: List<Offset>,
    /** Hi-fi: the rain's size per cell near the coast (see [coastRoom]). */
    val rainScale: FloatArray,
)

/**
 * Hi-fi's room for the coast, one factor per map cell: none in the coast cells and their
 * neighbours (where lo-fi draws its black halo), then two rings where the rain's dots grow
 * back to full size. Shrinking the rain itself, rather than drawing the halo over it, ends
 * it in whole, smaller dots instead of dots with an edge cut off.
 */
private fun coastRoom(coast: DotMask): FloatArray {
    val clear = coast.dilate()
    val ring1 = clear.dilate()
    val ring2 = ring1.dilate()
    return FloatArray(RadarMap.COLS * RadarMap.ROWS) { i ->
        val col = i % RadarMap.COLS
        val row = i / RadarMap.COLS
        when {
            clear[col, row] -> 0f
            ring1[col, row] -> COAST_RING_1
            ring2[col, row] -> COAST_RING_2
            else -> 1f
        }
    }
}


/** What one rain image is drawn from. */
private data class RainInput(val frames: List<RadarFrame>, val minute: Int, val phase: Int, val scale: FloatArray?)

/** A town shown on the map: its dot in design px, and whether its name goes left of it. */
internal data class TownMark(val name: String, val x: Float, val y: Float, val labelLeft: Boolean)

/**
 * Up to [max] towns for orientation, largest first: inside the map with room for the name,
 * clear of the place and its label, and of each other. Label widths are estimated from the
 * name's length (Superfine is about 17 design px per character).
 */
internal fun townMarks(extent: MapExtent, place: Place?, max: Int = 4): List<TownMark> {
    val taken = ArrayList<FloatArray>() // left, top, right, bottom in design px
    if (place != null && extent.contains(place.latitude, place.longitude)) {
        val x = extent.x(place.longitude)
        val y = extent.y(place.latitude)
        taken += floatArrayOf(x - 20f, y - 26f, x + 18f + labelWidth(place.name), y + 26f)
    }
    val out = ArrayList<TownMark>()
    for (town in Land.towns(extent.bounds())) {
        if (out.size >= max) break
        if (place != null && town.name.equals(place.name, ignoreCase = true)) continue
        val x = extent.x(town.lon)
        val y = extent.y(town.lat)
        if (x < 30f || x > RadarMap.WIDTH - 30f || y < 40f || y > RadarMap.HEIGHT - 40f) continue
        val width = labelWidth(town.name)
        val left = x + 16f + width > RadarMap.WIDTH - 10f
        val box = if (left) floatArrayOf(x - 16f - width, y - 26f, x + 12f, y + 26f)
        else floatArrayOf(x - 12f, y - 26f, x + 16f + width, y + 26f)
        if (box[0] < 0f) continue
        if (taken.any { it[0] < box[2] + PAD && box[0] < it[2] + PAD && it[1] < box[3] + PAD && box[1] < it[3] + PAD }) continue
        taken += box
        out += TownMark(town.name, x, y, left)
    }
    return out
}

/**
 * Every town on the map without a label, as a small dot: texture to find your way by. Not the
 * labelled towns, nor the place itself, nor anything within 40 px of another dot already taken
 * (towns come largest first, so the bigger of two neighbours stays).
 */
internal fun townDots(extent: MapExtent, place: Place?, labelled: List<TownMark> = townMarks(extent, place)): List<Offset> {
    val taken = ArrayList<Offset>()
    labelled.forEach { taken += Offset(it.x, it.y) }
    if (place != null) taken += Offset(extent.x(place.longitude), extent.y(place.latitude))
    val out = ArrayList<Offset>()
    for (town in Land.towns(extent.bounds())) {
        val p = Offset(extent.x(town.lon), extent.y(town.lat))
        if (taken.any { (it - p).getDistance() < MIN_DOT_GAP }) continue
        taken += p
        out += p
    }
    return out
}

private const val MIN_DOT_GAP = 40f

private fun labelWidth(name: String) = name.length * 17f + 20f
private const val PAD = 12f

/**
 * Graticule every 10′ of latitude and 20′ of longitude (about 19 km both ways around 59° N),
 * on whole pixels so the 1 px lines stay sharp.
 */
internal fun graticulePath(extent: MapExtent): Path = Path().apply {
    for (k in ceil(extent.latMin * 6).toInt()..floor(extent.latMax * 6).toInt()) {
        val y = floor(extent.y(k / 6.0)) + 0.5f
        moveTo(0f, y)
        lineTo(RadarMap.WIDTH, y)
    }
    for (k in ceil(extent.lonMin * 3).toInt()..floor(extent.lonMax * 3).toInt()) {
        val x = floor(extent.x(k / 3.0)) + 0.5f
        moveTo(x, 0f)
        lineTo(x, RadarMap.HEIGHT)
    }
}

private const val GRATICULE_ALPHA = 0.14f
private const val COAST_ALPHA = 0.7f
/** Hi-fi rain's level in the two rings around the coast's clear band. */
private const val COAST_RING_1 = 0.45f
private const val COAST_RING_2 = 0.75f
private const val BORDER_ALPHA = 0.45f
private const val ROAD_ALPHA = 0.35f
private const val CUT_ALPHA = 0.45f
private const val RIVER_ALPHA = 0.5f
private const val URBAN_ALPHA = 0.3f
private const val TOWN_DOT_ALPHA = 0.9f
private const val FLICKER_INTERVAL_MS = 200L

/** The map's notices (mode, "Updating…"): near the map's foot, in a black pill. */
private const val NOTICE_Y = 880f
/** The time line between Week and Today: its width, and the "now" mark's half height, in design px. */
private const val TIMELINE_WIDTH = 240f
private const val NOW_TICK_HALF = 9f

/** A short notice centred near the foot of the map, in a black pill so it reads over rain. */
@Composable
private fun BoxScope.MapNotice(text: String?) {
    if (text == null) return
    LightText(
        text = text,
        variant = LightTextVariant.Superfine,
        lighten = true,
        maxLines = 1,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .offset(y = NOTICE_Y.dpx())
            .background(Color.Black, RoundedCornerShape(24.dpx()))
            .padding(horizontal = 14.dpx(), vertical = 2.dpx()),
    )
}

/**
 * The tiny time line between Week and Today: ±90 min, a mark at now, a dot at the time shown.
 * Not touchable; the line starts where the radar data does.
 */
@Composable
private fun TimeLine(minute: Int, firstMinute: Int) {
    val colors = LightThemeTokens.colors
    Canvas(modifier = Modifier.size(TIMELINE_WIDTH.dpx(), 40.dpx())) {
        val s = size.width / TIMELINE_WIDTH
        val total = RadarViewModel.LAST_MINUTE.toFloat()
        val y = size.height / 2f
        val start = firstMinute / total * size.width
        drawRect(colors.contentSecondary.copy(alpha = 0.5f), Offset(start, y - s), Size(size.width - start, 2f * s))
        drawRect(colors.contentSecondary, Offset(size.width / 2f - s, y - NOW_TICK_HALF * s), Size(2f * s, 2f * NOW_TICK_HALF * s))
        drawCircle(colors.content, radius = 6f * s, center = Offset(minute / total * size.width, y))
    }
}
/** Minutes a drag across the whole map moves the time. */
private const val SCRUB_MINUTES_PER_WIDTH = 180f
