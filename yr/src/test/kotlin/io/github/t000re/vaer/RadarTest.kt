package io.github.t000re.vaer

import java.time.Instant
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RadarTest {
    init {
        Land.install { java.io.File("src/main/assets/${Land.ASSET}").readBytes() }
    }

    private val stavanger = MapExtent(59.0, 5.8)

    @Test
    fun `the map is the same 100 x 89 km everywhere`() {
        assertEquals(4.925, stavanger.lonMin, 0.01)
        assertEquals(6.675, stavanger.lonMax, 0.01)
        assertEquals(59.0 - 0.8 / 2, stavanger.latMin, 1e-9)
        val tromso = MapExtent.around(69.6492, 18.9553)
        assertEquals(69.65, tromso.centerLat, 1e-9)
        assertTrue(tromso.lonMax - tromso.lonMin > stavanger.lonMax - stavanger.lonMin)
        assertEquals(540f, tromso.x(tromso.centerLon), 0.01f)
        assertEquals(RadarMap.HEIGHT / 2f, tromso.y(tromso.centerLat), 0.01f)
    }

    @Test
    fun `grid window covers the map corners, and is null outside the radar area`() {
        val w = stavanger.window!!
        for (lat in listOf(stavanger.latMin, stavanger.latMax)) {
            for (lon in listOf(stavanger.lonMin, stavanger.lonMax)) {
                val (x, y) = NordicLcc.forward(lat, lon)
                assertTrue(x in NordicLcc.X0 + 1000.0 * w.i0..NordicLcc.X0 + 1000.0 * w.i1, "x=$x for $lat,$lon")
                assertTrue(y in NordicLcc.Y0 - 1000.0 * w.j1..NordicLcc.Y0 - 1000.0 * w.j0, "y=$y for $lat,$lon")
            }
        }
        assertEquals("%5B1478:1:1586%5D%5B211:1:328%5D", w.query)
        assertEquals(null, MapExtent.around(48.8566, 2.3522).window, "Paris")
        assertEquals(null, MapExtent.around(-33.87, 151.21).window, "Sydney")
        assertTrue(MapExtent.around(69.65, 18.96).window != null, "Tromsø")
        // The projection origin maps to (0, 0).
        val (x0, y0) = NordicLcc.forward(63.0, 15.0)
        assertTrue(abs(x0) < 1e-6 && abs(y0) < 1e-6)
    }

    @Test
    fun `parses OPeNDAP ascii and resamples onto the map`() {
        val grid = RadarGrid.parseAscii(sample(rate = 10f))
        assertEquals(2, grid.times.size)
        assertEquals(1796736300L, grid.times[0])
        val levels = grid.toMapLevels(0, stavanger)
        assertEquals(RadarMap.COLS * RadarMap.ROWS, levels.size)
        assertTrue(levels.all { RadarMap.densityOfLevel(it) == 1f }, "10 mm/h everywhere should be full density")
        assertTrue(grid.toMapLevels(1, stavanger).all { it == 0f }, "fill values read as no rain")
    }

    @Test
    fun `light rain is visible, a trace is not`() {
        assertEquals(0f, RadarMap.density(0.01f))
        assertEquals(0f, RadarMap.density(Float.NaN))
        // Six classes, the two lightest merged into one: five densities.
        assertEquals(
            listOf(0.15f, 0.15f, 0.3f, 0.5f, 0.75f, 1f),
            listOf(0.1f, 0.7f, 1.5f, 3f, 7f, 20f).map(RadarMap::density),
        )
        // Levels carry the same classes, edges included, and grow with the rate.
        for (r in listOf(0.01f, 0.1f, 0.7f, 1f, 1.5f, 2f, 3f, 5f, 7f, 10f, 20f)) {
            assertEquals(RadarMap.density(r), RadarMap.densityOfLevel(RadarMap.level(r)), "rate $r")
        }
        assertTrue(RadarMap.level(0.5f) < RadarMap.level(5f) && RadarMap.level(5f) < RadarMap.level(50f))
        assertEquals(1f, RadarMap.level(50f))
    }

    @Test
    fun `every land tile decodes to the byte`() {
        val file = Land.LandFile.parse(java.io.File("src/main/assets/${Land.ASSET}").readBytes())
        assertTrue(file.tileCount > 800, "tiles ${file.tileCount}")
        // A tile with Stavanger's coast; decoding checks it reads exactly the tile's bytes.
        val runs = file.tile(Land.key(58, 5))
        assertTrue(runs.isNotEmpty() && runs.all { r -> r.toList().chunked(2).all { (lon, lat) -> lon in 4.9..6.1 && lat in 57.9..59.1 } })
        for (lat in -90 until 90) for (lon in -180 until 180) file.tile(Land.key(lat, lon))
        assertEquals(null, file.corner(10, 10))
    }

    @Test
    fun `known places are land, open water is sea`() {
        // Natural Earth 1:10m is coarse: city centres on a harbour (Stavanger, Copenhagen) can fall
        // just inside the water line, and Tromsøya is missing, so these points are a little inland.
        val land = mapOf(
            "Stavanger, Madla" to (58.955 to 5.690), "Oslo" to (59.913 to 10.752), "Bergen" to (60.392 to 5.324),
            "Tromsdalen" to (69.68 to 19.2), "Stockholm, Täby (the centre is in Mälaren here)" to (59.44 to 18.07), "Helsinki" to (60.170 to 24.938),
            "Copenhagen, Valby" to (55.70 to 12.45), "Inland Sweden" to (62.0 to 15.0), "Edinburgh" to (55.953 to -3.188),
            "Paris" to (48.857 to 2.352), "Madrid" to (40.417 to -3.704), "Berlin" to (52.52 to 13.405),
            "Rome" to (41.9 to 12.5), "Reykjavik, inland" to (64.12 to -21.8), "Denver" to (39.74 to -104.99),
            "Atlanta" to (33.75 to -84.39), "Spokane" to (47.66 to -117.43), "Chicago, west side" to (41.88 to -87.75),
        )
        val sea = mapOf(
            "North Sea" to (58.0 to 3.0), "Boknafjorden" to (59.15 to 5.6), "Skagerrak" to (58.0 to 9.0),
            "Gulf of Bothnia" to (62.5 to 20.0), "Baltic" to (56.5 to 18.5), "Barents Sea" to (72.0 to 30.0),
            "Atlantic" to (60.0 to -8.0), "Bay of Biscay" to (45.0 to -4.0),
            "Mediterranean" to (38.0 to 5.0), "Denmark Strait" to (66.0 to -25.0), "Gulf of Mexico" to (26.0 to -90.0),
            "Off New York" to (40.0 to -72.0), "Pacific off Oregon" to (44.0 to -127.0),
            "Cairo (outside the areas)" to (30.04 to 31.24),
            "Lake Michigan" to (43.5 to -87.0), "Vänern" to (59.0 to 13.75), "Lake Geneva" to (46.45 to 6.55),
            "Lake Constance" to (47.6 to 9.4), "Lake Okeechobee" to (26.95 to -80.8), "Inari" to (69.0 to 27.8),
        )
        for ((name, p) in land) assertTrue(Land.isLand(p.first, p.second), "$name should be land")
        for ((name, p) in sea) assertTrue(!Land.isLand(p.first, p.second), "$name should be sea")
    }

    @Test
    fun `islands in lakes are land again`() {
        assertTrue(Land.isLand(45.8, -82.3), "Manitoulin Island in Lake Huron")
    }

    @Test
    fun `borders show as a sparse dotted line where there is one`() {
        val halden = MapExtent.around(59.1, 11.5) // the Norway–Sweden border runs through it
        val border = Land.borders(halden, RadarMap.COLS, RadarMap.ROWS)
        assertTrue(border.count in 30..400, "border cells ${border.count}")
        assertEquals(0, Land.borders(stavanger, RadarMap.COLS, RadarMap.ROWS).count)
    }

    @Test
    fun `towns come largest first and the map picks a few that fit`() {
        val towns = Land.towns(stavanger.bounds())
        assertTrue(towns.any { it.name == "Stavanger" }, towns.toString())
        assertEquals(towns.sortedByDescending { it.population }, towns)
        val oslo = MapExtent.around(59.91, 10.75)
        val place = Place(59.91, 10.75, "Oslo")
        val marks = townMarks(oslo, place)
        assertTrue(marks.size <= 3 && marks.none { it.name == "Oslo" }, marks.toString())
        for (m in marks) assertTrue(m.x in 0f..RadarMap.WIDTH && m.y in 0f..RadarMap.HEIGHT)
        // Inland, with no coast at all, there is still something to go by.
        val madrid = MapExtent.around(40.42, -3.70)
        assertTrue(townMarks(madrid, Place(40.42, -3.70, "Madrid")).isNotEmpty() || Land.borders(madrid, RadarMap.COLS, RadarMap.ROWS).count > 0)
    }

    @Test
    fun `the Stavanger map is part land, part sea`() {
        val mask = Land.mask(stavanger, RadarMap.COLS, RadarMap.ROWS)
        val share = mask.count / (RadarMap.COLS * RadarMap.ROWS).toFloat()
        assertTrue(share in 0.2f..0.8f, "land share $share")
    }

    @Test
    fun `coast cells sit between land and sea and are a thin line`() {
        val coast = Land.coast(stavanger, RadarMap.COLS, RadarMap.ROWS)
        val share = coast.count / (RadarMap.COLS * RadarMap.ROWS).toFloat()
        assertTrue(share in 0.01f..0.25f, "coast share $share")
        // Every coast cell has land and sea within a cell's reach on the finer grid.
        val land = Land.mask(stavanger, RadarMap.COLS, RadarMap.ROWS)
        val wide = land.dilate()
        val sea = DotMask(RadarMap.COLS, RadarMap.ROWS).apply {
            for (c in 0 until RadarMap.COLS) for (r in 0 until RadarMap.ROWS) this[c, r] = !land[c, r]
        }.dilate()
        // Allow a few strays: a skerry in the coastline data can be too small for the land mask.
        var strays = 0
        for (c in 0 until RadarMap.COLS) for (r in 0 until RadarMap.ROWS) {
            if (coast[c, r] && !(wide[c, r] && sea[c, r])) strays++
        }
        assertTrue(strays <= coast.count / 200, "$strays of ${coast.count} coast cells are not next to land and sea")
    }

    @Test
    fun `graticule lines fall every 10 minutes of latitude`() {
        // The 0.8° map has four or five lines: 58°40′ … 59°20′ here.
        val lats = (Math.ceil(stavanger.latMin * 6).toInt()..Math.floor(stavanger.latMax * 6).toInt()).map { it / 6.0 }
        assertTrue(lats.size in 4..5, "lines $lats")
    }

    /** A 2-step, 87 × 115 grid shaped like the real response: step 0 all [rate], step 1 fill values. */
    private fun sample(rate: Float, rows: Int = 140, cols: Int = 125): String = buildString {
        appendLine("Dataset {")
        appendLine("} radarnowcasting/x.nc;")
        appendLine("---------------------------------------------")
        appendLine("lwe_precipitation_rate.lwe_precipitation_rate[2][$rows][$cols]")
        for (t in 0 until 2) for (y in 0 until rows) {
            val v = if (t == 0) rate.toString() else "9.96921E36"
            appendLine("[$t][$y], " + List(cols) { v }.joinToString(", "))
        }
        appendLine()
        appendLine("lwe_precipitation_rate.time[2]")
        appendLine("1796736300, 1796736600")
        appendLine()
        appendLine("lwe_precipitation_rate.Yc[$rows]")
        appendLine(List(rows) { (-338000 - 1000 * it).toFloat() }.joinToString(", "))
        appendLine()
        appendLine("lwe_precipitation_rate.Xc[$cols]")
        appendLine(List(cols) { (-589000 + 1000 * it).toFloat() }.joinToString(", "))
    }

    @Test
    fun `london gets roads, the Thames, its urban outline and town dots`() {
        val london = MapExtent.around(51.507, -0.128)
        val cols = RadarMap.COLS
        val rows = RadarMap.ROWS
        assertTrue(Land.roads(london, cols, rows).count > 300, "roads")
        assertTrue(Land.rivers(london, cols, rows).count > 50, "Thames")
        assertTrue(Land.urban(london, cols, rows).count > 100, "urban outline")
        // Open sea has none of them.
        val northSea = MapExtent.around(56.0, 3.0)
        assertEquals(0, Land.roads(northSea, cols, rows).count + Land.rivers(northSea, cols, rows).count + Land.urban(northSea, cols, rows).count)
        // Town dots stay 40 px apart and clear of the labelled towns and the place.
        val place = Place(51.507, -0.128, "London")
        val marks = townMarks(london, place)
        val dots = townDots(london, place, marks)
        assertTrue(dots.size > 20, "dots ${dots.size}")
        val all = dots + marks.map { androidx.compose.ui.geometry.Offset(it.x, it.y) }
        for (i in all.indices) for (j in i + 1 until all.size) assertTrue((all[i] - all[j]).getDistance() >= 40f)
    }
}

class PlaceSearchTest {
    @Test
    fun `search results drop near-duplicates and keep type and municipality`() {
        val body = """{"navn":[
            {"skrivemåte":"Sola","navneobjekttype":"Tettsted","kommuner":[{"kommunenavn":"Sola"}],"representasjonspunkt":{"nord":58.88855,"øst":5.65289}},
            {"skrivemåte":"Sola","navneobjekttype":"Kommune","kommuner":[{"kommunenavn":"Sola"}],"representasjonspunkt":{"nord":58.88806,"øst":5.64728}},
            {"skrivemåte":"Sola","navneobjekttype":"Bekk","kommuner":[{"kommunenavn":"Orkland"}],"representasjonspunkt":{"nord":63.19849,"øst":9.80579}},
            {"skrivemåte":"Mangler punkt","navneobjekttype":"Gard"}
        ]}"""
        val places = MetApi.distinctPlaces(MetApi.parsePlaceSearch(body))
        assertEquals(listOf("Tettsted, Sola", "Bekk, Orkland"), places.map { it.detail })
        assertEquals(58.88855, places[0].latitude)
        assertEquals("Europe/Oslo", places[0].timeZone)
    }

    @Test
    fun `worldwide search keeps region, country and time zone`() {
        val body = """{"results":[
            {"name":"Bergen","latitude":60.39299,"longitude":5.32415,"timezone":"Europe/Oslo","country":"Norway","admin1":"Vestland"},
            {"name":"Bergen","latitude":52.66917,"longitude":4.70417,"timezone":"Europe/Amsterdam","country":"The Netherlands","admin1":"North Holland"},
            {"name":"Singapore","latitude":1.28967,"longitude":103.85007,"timezone":"Asia/Singapore","country":"Singapore","admin1":"Singapore"}
        ]}"""
        val places = MetApi.parseOpenMeteoSearch(body)
        assertEquals(listOf("Vestland, Norway", "North Holland, The Netherlands", "Singapore"), places.map { it.detail })
        assertEquals("Europe/Amsterdam", places[1].timeZone)
        assertEquals(emptyList(), MetApi.parseOpenMeteoSearch("""{"generationtime_ms":0.1}"""))
    }

    @Test
    fun `exact names come before prefix matches`() {
        val places = listOf(Place(17.7, 75.9, "Solapur"), Place(-15.9, 167.6, "Sola"), Place(58.9, 5.6, "Sola"))
        assertEquals(listOf("Sola", "Sola", "Solapur"), MetApi.exactFirst("sola ", places).map { it.name })
    }

    @Test
    fun `reverse lookup prefers the town`() {
        assertEquals("Paris", MetApi.parseReverse("""{"name":"Paris","address":{"city":"Paris","country":"France"}}"""))
        assertEquals("Hemsedal", MetApi.parseReverse("""{"name":"x","address":{"village":"Hemsedal"}}"""))
    }

}
