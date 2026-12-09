#!/usr/bin/env python3
"""
Generates yr/src/main/assets/land.bin, the map's reference data for the areas Vær has radar
for (the Nordics and Europe, Iceland, the contiguous US): land and water (coastline and
lakes), country borders, major roads, rivers and urban areas from Natural Earth 1:10m
(public domain), and towns from GeoNames (CC BY 4.0).

1. Download the layers (about 130 MB) into one folder:

   for f in ne_10m_coastline ne_10m_lakes ne_10m_lakes_europe ne_10m_lakes_north_america \
            ne_10m_admin_0_boundary_lines_land ne_10m_roads ne_10m_urban_areas \
            ne_10m_rivers_lake_centerlines ne_10m_rivers_europe ne_10m_rivers_north_america; do
     curl -L -o $f.geojson \
       https://raw.githubusercontent.com/nvkelso/natural-earth-vector/master/geojson/$f.geojson
   done
   curl -L -o cities15000.zip https://download.geonames.org/export/dump/cities15000.zip
   unzip cities15000.zip

2. python3 -I yr/tools/make_land.py <that folder> yr/src/main/assets/land.bin

How land is found (see Land.kt): the coastline and the lake shores are closed curves, so every
time a path crosses one, it goes from land to water or back. Each region is cut into 1° × 1°
tiles. Each tile stores
  - every shore segment that touches it (as runs of points, so lines stay connected), and
  - one bit: is the tile's south-west corner land?
The app starts at that corner, walks north along the tile's west edge to the point's
latitude, then east to the point, and flips land/water at each crossing. The corner bits are
computed here by walking east along each tile row from the region's west edge, which is open
sea for every row of the region (that is how the regions are drawn).

Borders, roads, rivers and urban outlines are stored the same way, each in its own tiles
(they don't take part in land and water). Towns are a list, largest first.

Coordinates are integers in 1e-4 degrees. The corner is sampled half a quantum (5e-5°) inside
the tile, so it never lies exactly on a shore point; Land.kt uses the same offset.

File layout (big-endian):
  "LAND", int version (4), short region count
  per region: short latMin, latMax, lonMin, lonMax, then the corner bits row by row from the
    south-west, packed 8 per byte, most significant bit first
  shore, border, road, river and urban tiles, in that order, each as: int tile count; per tile: int key
    ((lat + 90) * 360 + lon + 180), int offset, int length; then the bodies (offsets count from
    the first body). A body: varint run count; per run: varint point count, then zigzag
    varints: the first point absolute (lon, lat), the rest as deltas
  int town count; per town: int lat, int lon (1e-4°), int population, short name length, UTF-8 name
"""
import json
import math
import struct
import sys

# (name, lat_min, lat_max, lon_min, lon_max). The west edge must be open sea on every row.
REGIONS = [
    # MET's Nordic radar grid and EUMETNET OPERA's European composite. 11 °W runs west of
    # Ireland, Portugal and Morocco, and east of Iceland and Jan Mayen.
    ("europe", 34, 74, -11, 45),
    # Iceland, between Greenland (35 °W at 66 °N) and the European region.
    ("iceland", 62, 67, -26, -11),
    # The contiguous US (NEXRAD via Iowa Environmental Mesonet), from the open Pacific.
    ("us", 23, 51, -130, -64),
]

LAKE_FILES = ["ne_10m_lakes", "ne_10m_lakes_europe", "ne_10m_lakes_north_america"]
MIN_LAKE_KM2 = 2.0   # smaller lakes would be a speck of coast dots
SKIPPED_BORDERS = {"Overlay limit", "Lease limit", "Unrecognized"}
MAX_SECONDARY_ROAD_RANK = 4  # "Secondary Highway" this important: E6 and E39 in Norway
RIVER_FILES = ["ne_10m_rivers_lake_centerlines", "ne_10m_rivers_europe", "ne_10m_rivers_north_america"]
MAX_RIVER_RANK = 11   # the regional files go to 12, every brook
MIN_URBAN_KM2 = 5.0
MIN_TOWN_POPULATION = 15_000
# GeoNames codes for parts of a city, historical, abandoned or destroyed places: not towns.
SKIPPED_TOWN_CODES = {"PPLX", "PPLH", "PPLQ", "PPLW", "PPLCH"}

TOLERANCE_M = 50.0   # Douglas–Peucker; the map is about 93 m per design px
SCALE = 10_000       # 1e-4 degrees
EPS = 0.5            # corner offset, in 1e-4° units (= 5e-5°)


def key(lat_floor, lon_floor):
    return (lat_floor + 90) * 360 + lon_floor + 180


def metres(p, lat0):
    return (p[0] * math.cos(math.radians(lat0)) * 111_320.0, p[1] * 111_320.0)


def perpendicular(p, a, b):
    (x, y), (x1, y1), (x2, y2) = p, a, b
    dx, dy = x2 - x1, y2 - y1
    if dx == 0 and dy == 0:
        return math.hypot(x - x1, y - y1)
    return abs(dy * x - dx * y + x2 * y1 - y2 * x1) / math.hypot(dx, dy)


def simplify(points):
    """Douglas–Peucker in local metres, iterative. Keeps both ends, so pieces still join."""
    if len(points) < 3:
        return points
    lat0 = points[0][1]
    m = [metres(p, lat0) for p in points]
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        start, end = stack.pop()
        best, index = 0.0, None
        for i in range(start + 1, end):
            d = perpendicular(m[i], m[start], m[end])
            if d > best:
                best, index = d, i
        if index is not None and best > TOLERANCE_M:
            keep[index] = True
            stack.append((start, index))
            stack.append((index, end))
    return [p for p, k in zip(points, keep) if k]


def quantize(points):
    out = []
    for lon, lat in points:
        q = (round(lon * SCALE), round(lat * SCALE))
        if not out or out[-1] != q:
            out.append(q)
    return out


def touches(seg, x0, y0, x1, y1):
    """Does segment seg (ints) touch the closed rectangle [x0, x1] × [y0, y1]? Liang–Barsky."""
    (ax, ay), (bx, by) = seg
    dx, dy = bx - ax, by - ay
    t0, t1 = 0.0, 1.0
    for p, q in ((-dx, ax - x0), (dx, x1 - ax), (-dy, ay - y0), (dy, y1 - ay)):
        if p == 0:
            if q < 0:
                return False
        else:
            t = q / p
            if p < 0:
                t0 = max(t0, t)
            else:
                t1 = min(t1, t)
            if t0 > t1:
                return False
    return True


def in_region(lat, lon):
    return any(r[1] <= lat < r[2] and r[3] <= lon < r[4] for r in REGIONS)


def tiles_of(seg):
    """Keys of every tile (inside a region) the segment touches."""
    (ax, ay), (bx, by) = seg
    out = []
    for lat in range(math.floor(min(ay, by) / SCALE), math.floor(max(ay, by) / SCALE) + 1):
        for lon in range(math.floor(min(ax, bx) / SCALE), math.floor(max(ax, bx) / SCALE) + 1):
            if not in_region(lat, lon):
                continue
            if touches(seg, lon * SCALE, lat * SCALE, (lon + 1) * SCALE, (lat + 1) * SCALE):
                out.append(key(lat, lon))
    return out


def varint(n, out):
    while True:
        byte = n & 0x7F
        n >>= 7
        if n:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return


def zigzag(n):
    return (n << 1) ^ (n >> 63)


def encode(runs):
    out = bytearray()
    varint(len(runs), out)
    for run in runs:
        varint(len(run), out)
        px = py = 0
        for x, y in run:
            varint(zigzag(x - px), out)
            varint(zigzag(y - py), out)
            px, py = x, y
    return bytes(out)


def corner_bits(lines, region):
    """1 where a tile's south-west corner is land, row by row from the region's south-west."""
    _, lat_min, lat_max, lon_min, lon_max = region
    bits = []
    for lat in range(lat_min, lat_max):
        y = lat * SCALE + EPS
        xs = []
        for line in lines:
            for (ax, ay), (bx, by) in zip(line, line[1:]):
                if (ay > y) != (by > y):
                    xs.append(ax + (y - ay) * (bx - ax) / (by - ay))
        start = lon_min * SCALE
        for lon in range(lon_min, lon_max):
            x = lon * SCALE + EPS
            crossings = sum(1 for c in xs if start < c < x)
            bits.append(crossings % 2)
    return bits


def pack(bits):
    out = bytearray((len(bits) + 7) // 8)
    for i, b in enumerate(bits):
        if b:
            out[i // 8] |= 0x80 >> (i % 8)
    return bytes(out)


def tile_runs(lines):
    """Every segment goes to every tile it touches; consecutive segments in a tile form one run."""
    tiles = {}
    for line in lines:
        per_tile = {}
        for i, seg in enumerate(zip(line, line[1:])):
            for k in tiles_of(seg):
                per_tile.setdefault(k, []).append(i)
        for k, indices in per_tile.items():
            run_start = prev = indices[0]
            for i in indices[1:] + [None]:
                if i is None or i != prev + 1:
                    tiles.setdefault(k, []).append(line[run_start:prev + 2])
                    run_start = i
                if i is not None:
                    prev = i
    return tiles


def tile_layer(tiles):
    """int tile count; per tile int key, offset, length; then the bodies."""
    bodies = {k: encode(v) for k, v in sorted(tiles.items())}
    out = bytearray(struct.pack(">i", len(bodies)))
    offset = 0
    for k, body in bodies.items():
        out += struct.pack(">iii", k, offset, len(body))
        offset += len(body)
    for body in bodies.values():
        out += body
    return out, len(bodies)


def near_regions(points, margin=2):
    return any(r[3] - margin <= lon <= r[4] + margin and r[1] - margin <= lat <= r[2] + margin
               for lon, lat in points for r in REGIONS)


def load(directory, name):
    with open(f"{directory}/{name}.geojson", encoding="utf-8") as f:
        return json.load(f)["features"]


def parts_of(geometry):
    t, c = geometry["type"], geometry["coordinates"]
    if t == "LineString":
        return [c]
    if t in ("MultiLineString", "Polygon"):
        return c
    if t == "MultiPolygon":
        return [ring for polygon in c for ring in polygon]
    return []


def ring_area_km2(points):
    lat0 = points[0][1]
    m = [metres(p, lat0) for p in points]
    a = sum(x1 * y2 - x2 * y1 for (x1, y1), (x2, y2) in zip(m, m[1:] + m[:1]))
    return abs(a) / 2 / 1e6


def lake_rings(directory):
    """Lake shores (outer rings and islands), closed. The regional files add smaller lakes;
    a ring whose box matches one already taken is the same lake twice, which would cancel out."""
    rings, boxes = [], []
    for name in LAKE_FILES:
        for feature in load(directory, name):
            for part in parts_of(feature["geometry"]):
                points = [(p[0], p[1]) for p in part]
                if len(points) < 4 or not near_regions(points, 0) or ring_area_km2(points) < MIN_LAKE_KM2:
                    continue
                xs = [p[0] for p in points]
                ys = [p[1] for p in points]
                box = (min(xs), min(ys), max(xs), max(ys))
                if any(all(abs(a - b) < 0.01 for a, b in zip(box, other)) for other in boxes):
                    continue
                boxes.append(box)
                q = quantize(simplify(points))
                if q[0] != q[-1]:
                    q.append(q[0])
                if len(q) >= 4:
                    rings.append(q)
    return rings


def lines_of(features, keep=lambda props: True, closed_min_km2=None):
    """Simplified, quantized lines of the features near the regions. With [closed_min_km2],
    polygon rings (outlines) of at least that area."""
    out = []
    for feature in features:
        if feature["geometry"] is None or not keep(feature["properties"]):
            continue
        for part in parts_of(feature["geometry"]):
            points = [(p[0], p[1]) for p in part]
            if len(points) < 2 or not near_regions(points, 0):
                continue
            if closed_min_km2 is not None and ring_area_km2(points) < closed_min_km2:
                continue
            q = quantize(simplify(points))
            if len(q) >= 2:
                out.append(q)
    return out


def road_ok(props):
    """Motorways and main roads ("Major Highway"), plus the most important secondary highways,
    which are the trunk routes where there are no motorways."""
    kind, rank = props.get("type"), props.get("scalerank") or 99
    return kind == "Major Highway" or (kind == "Secondary Highway" and rank <= MAX_SECONDARY_ROAD_RANK)


def river_rank_ok(props):
    rank = props.get("scalerank")
    return "Lake Centerline" not in (props.get("featurecla") or "") and rank is not None and rank <= MAX_RIVER_RANK


def geonames_towns(directory):
    """(population, name, lat, lon) from GeoNames cities15000.txt, inside the regions."""
    towns = []
    with open(f"{directory}/cities15000.txt", encoding="utf-8") as f:
        for line in f:
            c = line.rstrip("\n").split("\t")
            name, lat, lon, code, population = c[1], float(c[4]), float(c[5]), c[7], int(c[14] or 0)
            if code in SKIPPED_TOWN_CODES or population < MIN_TOWN_POPULATION:
                continue
            if in_region(math.floor(lat), math.floor(lon)):
                towns.append((population, name, lat, lon))
    towns.sort(key=lambda t: -t[0])
    return towns


def main(directory, dst):
    lines = []
    total_in = 0
    for feature in load(directory, "ne_10m_coastline"):
        for part in parts_of(feature["geometry"]):
            points = [(p[0], p[1]) for p in part]
            if not near_regions(points):
                continue
            total_in += len(points)
            q = quantize(simplify(points))
            if len(q) >= 2:
                lines.append(q)
    coast_lines = len(lines)
    # Lake shores are closed curves too, so they join the coastline: crossing one flips land and water.
    lines += lake_rings(directory)
    lakes = len(lines) - coast_lines

    borders = []
    for feature in load(directory, "ne_10m_admin_0_boundary_lines_land"):
        if feature["properties"]["FEATURECLA"] in SKIPPED_BORDERS:
            continue
        for part in parts_of(feature["geometry"]):
            points = [(p[0], p[1]) for p in part]
            if near_regions(points, 0):
                q = quantize(simplify(points))
                if len(q) >= 2:
                    borders.append(q)

    roads = lines_of(load(directory, "ne_10m_roads"), road_ok)
    rivers = [l for name in RIVER_FILES for l in lines_of(load(directory, name), river_rank_ok)]
    urban = lines_of(load(directory, "ne_10m_urban_areas"), closed_min_km2=MIN_URBAN_KM2)
    towns = geonames_towns(directory)

    out = bytearray(b"LAND")
    out += struct.pack(">ih", 4, len(REGIONS))
    stats = []
    for region in REGIONS:
        _, lat_min, lat_max, lon_min, lon_max = region
        near = [l for l in lines if any(lat_min - 1 <= y / SCALE <= lat_max + 1 for _, y in l)]
        bits = corner_bits(near, region)
        out += struct.pack(">hhhh", lat_min, lat_max, lon_min, lon_max) + pack(bits)
        stats.append(f"{region[0]}: {sum(bits)} of {len(bits)} corners land")
    coast, coast_tiles = tile_layer(tile_runs(lines))
    border, border_tiles = tile_layer(tile_runs(borders))
    out += coast + border
    sizes = {}
    for name, layer in (("road", roads), ("river", rivers), ("urban", urban)):
        data, count = tile_layer(tile_runs(layer))
        sizes[name] = f"{count} tiles, {len(data) // 1024} KB"
        out += data
    out += struct.pack(">i", len(towns))
    for pop, name, lat, lon in towns:
        encoded = name.encode("utf-8")
        out += struct.pack(">iiih", round(lat * SCALE), round(lon * SCALE), pop, len(encoded)) + encoded
    with open(dst, "wb") as f:
        f.write(out)
    points = sum(len(l) for l in lines)
    print(f"{coast_tiles} coast tiles ({lakes} lake rings), {points} points (coast from {total_in}); "
          f"{border_tiles} border tiles; {sizes}; {len(towns)} towns; {len(out)} bytes; " + "; ".join(stats))


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: make_land.py <folder with the Natural Earth files> land.bin")
    main(sys.argv[1], sys.argv[2])
