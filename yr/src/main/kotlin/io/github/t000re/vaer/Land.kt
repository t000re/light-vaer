package io.github.t000re.vaer

import java.nio.ByteBuffer
import kotlin.math.floor

/**
 * Map references from the asset land.bin, for the areas Vær has radar for (the Nordics and
 * Europe, Iceland, the contiguous US), from Natural Earth 1:10m: land and water (the coastline
 * and lake shores in 1° × 1° tiles), country borders, and towns. See yr/tools/make_land.py for
 * how it is made and laid out.
 *
 * The coastline is a set of closed curves, so crossing it always flips land and sea. Each
 * tile knows whether its south-west corner is land. To classify a point, walk from that
 * corner north along the tile's west edge to the point's latitude, then east to the point,
 * flipping at every coastline crossing. Outside the covered areas everything is sea.
 *
 * The SDK allows no reflection or resource streams, so the screen hands over the asset with
 * [install] (via lightContext.readAsset); it is read and parsed the first time it is needed.
 */
object Land {
    const val ASSET = "land.bin"

    @Volatile private var source: (() -> ByteArray)? = null
    private val file: LandFile? by lazy { source?.let { LandFile.parse(it()) } }

    /** Where to read land.bin from. Only the first call counts. */
    fun install(read: () -> ByteArray) {
        if (source == null) source = read
    }

    fun key(latFloor: Int, lonFloor: Int): Int = (latFloor + 90) * 360 + lonFloor + 180

    /** Map cells ([cols] × [rows] over [extent]) whose centre is on land. */
    fun mask(extent: MapExtent, cols: Int, rows: Int): DotMask {
        val mask = DotMask(cols, rows)
        val data = file ?: return mask
        val tiles = HashMap<Int, List<DoubleArray>>()
        val lons = DoubleArray(cols) { extent.lonAt((it + 0.5) / cols) }
        for (row in 0 until rows) {
            val lat = extent.latAt((row + 0.5) / rows)
            var col = 0
            while (col < cols) {
                // Columns sharing a tile share the walk up the west edge and the row's crossings.
                val lonFloor = floor(lons[col]).toInt()
                var end = col
                while (end + 1 < cols && floor(lons[end + 1]).toInt() == lonFloor) end++
                val row0 = TileRow(data, tiles, floor(lat).toInt(), lonFloor, lat)
                for (c in col..end) if (row0.isLand(lons[c])) mask[c, row] = true
                col = end + 1
            }
        }
        return mask
    }

    /**
     * Coast cells: those with both land and sea among [samples]×[samples] points spread over
     * the cell. Everything else is all land or all sea.
     */
    fun coast(extent: MapExtent, cols: Int, rows: Int, samples: Int = 3): DotMask {
        val fine = mask(extent, cols * samples, rows * samples)
        val coast = DotMask(cols, rows)
        for (row in 0 until rows) for (col in 0 until cols) {
            var land = 0
            for (dy in 0 until samples) for (dx in 0 until samples) {
                if (fine[col * samples + dx, row * samples + dy]) land++
            }
            if (land in 1 until samples * samples) coast[col, row] = true
        }
        return coast
    }

    /** Is ([lat], [lon]) on land? */
    fun isLand(lat: Double, lon: Double): Boolean {
        val data = file ?: return false
        return TileRow(data, HashMap(), floor(lat).toInt(), floor(lon).toInt(), lat).isLand(lon)
    }

    /**
     * Cells along the country borders, one every [spacing] cells of the line's length, so a
     * border reads as a sparse dotted line next to the dense coast.
     */
    fun borders(extent: MapExtent, cols: Int, rows: Int, spacing: Double = 2.0): DotMask =
        dotted(file?.borders, extent, cols, rows, spacing)

    /** Cells along motorways, main roads and the main trunk routes (see make_land.py), every [spacing] cells. */
    fun roads(extent: MapExtent, cols: Int, rows: Int, spacing: Double = 1.0): DotMask =
        dotted(file?.roads, extent, cols, rows, spacing)

    /** Cells along the larger rivers, every [spacing] cells. */
    fun rivers(extent: MapExtent, cols: Int, rows: Int, spacing: Double = 1.0): DotMask =
        dotted(file?.rivers, extent, cols, rows, spacing)

    /** Cells along the outlines of built-up areas, every [spacing] cells. */
    fun urban(extent: MapExtent, cols: Int, rows: Int, spacing: Double = 2.0): DotMask =
        dotted(file?.urban, extent, cols, rows, spacing)

    /** Cells along the lines of [layer], one every [spacing] cells of the line's length. */
    private fun dotted(layer: TileLayer?, extent: MapExtent, cols: Int, rows: Int, spacing: Double): DotMask {
        val mask = DotMask(cols, rows)
        if (layer == null) return mask
        val b = extent.bounds(5.0)
        for (lat in floor(b.latMin).toInt()..floor(b.latMax).toInt()) {
            for (lon in floor(b.lonMin).toInt()..floor(b.lonMax).toInt()) {
                for (run in layer.tile(key(lat, lon))) {
                    // Tile runs overlap at tile edges; the phase starts from the run's first point,
                    // so a line crossing a tile edge may get two dots close together there. Fine.
                    var carry = 0.0
                    var i = 0
                    while (i + 3 < run.size) {
                        val x0 = (run[i] - extent.lonMin) / (extent.lonMax - extent.lonMin) * cols
                        val y0 = (extent.latMax - run[i + 1]) / (extent.latMax - extent.latMin) * rows
                        val x1 = (run[i + 2] - extent.lonMin) / (extent.lonMax - extent.lonMin) * cols
                        val y1 = (extent.latMax - run[i + 3]) / (extent.latMax - extent.latMin) * rows
                        val length = kotlin.math.hypot(x1 - x0, y1 - y0)
                        var d = carry
                        while (d < length) {
                            val t = d / length
                            val c = floor(x0 + (x1 - x0) * t).toInt()
                            val r = floor(y0 + (y1 - y0) * t).toInt()
                            if (c in 0 until cols && r in 0 until rows) mask[c, r] = true
                            d += spacing
                        }
                        carry = d - length
                        i += 2
                    }
                }
            }
        }
        return mask
    }

    /** A town from GeoNames (15 000 people or more). */
    data class Town(val name: String, val lat: Double, val lon: Double, val population: Int)

    /** Towns inside [bounds], largest first. */
    fun towns(bounds: GeoBounds): List<Town> =
        file?.towns?.filter { bounds.contains(it.lat, it.lon) } ?: emptyList()

    /** One row of one tile: the land state at its west edge, and where the row crosses the coast. */
    private class TileRow(
        data: LandFile,
        tiles: HashMap<Int, List<DoubleArray>>,
        latFloor: Int,
        lonFloor: Int,
        lat: Double,
    ) {
        private val corner = data.corner(latFloor, lonFloor)
        private val westX = lonFloor + EPS
        private val westState: Boolean
        private val crossings: DoubleArray

        init {
            val start = corner
            if (start == null) {
                westState = false
                crossings = DoubleArray(0)
            } else {
                var state: Boolean = start
                val cornerY = latFloor + EPS
                val xs = ArrayList<Double>()
                val runs = tiles.getOrPut(key(latFloor, lonFloor)) { data.shores.tile(key(latFloor, lonFloor)) }
                for (run in runs) {
                    var i = 0
                    while (i + 3 < run.size) {
                        val ax = run[i]; val ay = run[i + 1]; val bx = run[i + 2]; val by = run[i + 3]
                        // Up the west edge, from the corner to this row.
                        if ((ax > westX) != (bx > westX)) {
                            val y = ay + (westX - ax) * (by - ay) / (bx - ax)
                            if (y > cornerY && y < lat) state = !state
                        }
                        // Along this row: where it crosses the coast, east of the west edge.
                        if ((ay > lat) != (by > lat)) {
                            val x = ax + (lat - ay) * (bx - ax) / (by - ay)
                            if (x > westX) xs += x
                        }
                        i += 2
                    }
                }
                westState = state
                crossings = xs.toDoubleArray().also { it.sort() }
            }
        }

        fun isLand(lon: Double): Boolean {
            if (corner == null) return false
            var state = westState
            for (x in crossings) {
                if (x >= lon) break
                state = !state
            }
            return state
        }
    }

    /** One covered area: its 1° bounds and one land bit per tile corner. */
    private class Region(val latMin: Int, val latMax: Int, val lonMin: Int, val lonMax: Int, val bits: ByteArray)

    /** land.bin, parsed: regions, shore, border, road, river and urban tiles (decoded when asked for), and towns. */
    internal class LandFile private constructor(
        private val regions: List<Region>,
        val shores: TileLayer,
        val borders: TileLayer,
        val roads: TileLayer,
        val rivers: TileLayer,
        val urban: TileLayer,
        val towns: List<Town>,
    ) {
        val tileCount: Int get() = shores.size

        /** Is the tile's south-west corner land, or null outside every region. */
        fun corner(latFloor: Int, lonFloor: Int): Boolean? {
            val r = regions.firstOrNull { latFloor in it.latMin until it.latMax && lonFloor in it.lonMin until it.lonMax }
                ?: return null
            val i = (latFloor - r.latMin) * (r.lonMax - r.lonMin) + (lonFloor - r.lonMin)
            return (r.bits[i / 8].toInt() shr (7 - i % 8)) and 1 == 1
        }

        /** Shore runs touching tile [key] (see [TileLayer.tile]). */
        fun tile(key: Int): List<DoubleArray> = shores.tile(key)

        companion object {
            fun parse(bytes: ByteArray): LandFile {
                val buf = ByteBuffer.wrap(bytes) // big-endian
                val magic = ByteArray(4).also { buf.get(it) }
                require(String(magic, Charsets.US_ASCII) == "LAND") { "not a land file" }
                require(buf.int == 4) { "unknown land file version" }
                val regions = List(buf.short.toInt()) {
                    val latMin = buf.short.toInt()
                    val latMax = buf.short.toInt()
                    val lonMin = buf.short.toInt()
                    val lonMax = buf.short.toInt()
                    val bits = ByteArray(((latMax - latMin) * (lonMax - lonMin) + 7) / 8).also { buf.get(it) }
                    Region(latMin, latMax, lonMin, lonMax, bits)
                }
                val shores = TileLayer.read(buf)
                val borders = TileLayer.read(buf)
                val roads = TileLayer.read(buf)
                val rivers = TileLayer.read(buf)
                val urban = TileLayer.read(buf)
                val towns = List(buf.int) {
                    val lat = buf.int / SCALE
                    val lon = buf.int / SCALE
                    val population = buf.int
                    val name = ByteArray(buf.short.toInt() and 0xFFFF).also { buf.get(it) }
                    Town(String(name, Charsets.UTF_8), lat, lon, population)
                }
                return LandFile(regions, shores, borders, roads, rivers, urban, towns)
            }
        }
    }

    /** Line runs in 1° tiles: an index, and bodies decoded when asked for. */
    internal class TileLayer private constructor(
        private val keys: IntArray,
        private val offsets: IntArray,
        private val lengths: IntArray,
        private val bodies: ByteBuffer,
    ) {
        val size: Int get() = keys.size

        /** Runs touching tile [key], each as lon, lat, lon, lat … in degrees. */
        fun tile(key: Int): List<DoubleArray> {
            val index = keys.binarySearch(key)
            if (index < 0) return emptyList()
            val buf = bodies.duplicate()
            buf.position(offsets[index])
            val end = offsets[index] + lengths[index]
            val runs = ArrayList<DoubleArray>()
            repeat(varint(buf)) {
                val n = varint(buf)
                val out = DoubleArray(n * 2)
                var lon = 0
                var lat = 0
                for (p in 0 until n) {
                    lon += zigzag(varint(buf))
                    lat += zigzag(varint(buf))
                    out[p * 2] = lon / SCALE
                    out[p * 2 + 1] = lat / SCALE
                }
                runs += out
            }
            check(buf.position() == end) { "land tile $key: read ${buf.position() - offsets[index]} of ${lengths[index]} bytes" }
            return runs
        }

        companion object {
            /** Reads the index and takes the bodies that follow it, leaving [buf] just past them. */
            fun read(buf: ByteBuffer): TileLayer {
                val count = buf.int
                val keys = IntArray(count)
                val offsets = IntArray(count)
                val lengths = IntArray(count)
                var total = 0
                for (i in 0 until count) {
                    keys[i] = buf.int
                    offsets[i] = buf.int
                    lengths[i] = buf.int
                    total = maxOf(total, offsets[i] + lengths[i])
                }
                val bodies = buf.slice().also { it.limit(total) }
                buf.position(buf.position() + total)
                return TileLayer(keys, offsets, lengths, bodies)
            }

            private fun varint(buf: ByteBuffer): Int {
                var result = 0
                var shift = 0
                while (true) {
                    val b = buf.get().toInt() and 0xFF
                    result = result or ((b and 0x7F) shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }

            private fun zigzag(n: Int): Int = (n ushr 1) xor -(n and 1)
        }
    }

    private const val SCALE = 10_000.0

    /** Corner offset, half a data quantum (see make_land.py), so the corner never sits on a coast point. */
    private const val EPS = 0.5 / SCALE
}
