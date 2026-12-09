# Vær

A small weather tool for the [Light Phone III](https://www.thelightphone.com): black and white, type first, with dither as the only graphic element.

<p>
  <img src="yr/docs/today.png" width="270" alt="Today: 4° in Bergen, feels like −1°, wind 5 m/s, no rain, and the 90-minute rain chart">
  <img src="yr/docs/week.png" width="270" alt="Week: seven days with an icon, wind and temperature">
  <img src="yr/docs/map.png" width="270" alt="Map: rain radar around Bergen, with a tiny time line between Week and Today">
</p>

- **Today**: temperature, feels like, wind, rain and a 90-minute rain chart from radar. Scroll it with the wheel or a finger; double-tap it for 5-minute steps.
- **Week**: seven days. Tap a day for its hours.
- **Map**: the rain radar from 90 minutes back to 90 minutes ahead. Tap to play, drag sideways or turn the wheel to move in time, double-tap for Classic, Smooth or Hi-fi.
- **Location**: tap the place name. Search worldwide (it copes with typos), use GPS, pick a recent place, and change the settings (°C/°F, falling rain and snow, chart steps, map mode).

Works worldwide. Radar for the map and the rain chart covers the Nordic countries, most of Europe and the contiguous US.

## Data

- Forecasts: [MET Norway](https://api.met.no) Locationforecast and Nowcast (CC BY 4.0)
- Radar: MET Norway (Nordic), [EUMETNET OPERA](https://www.eumetnet.eu/opera) (Europe, CC BY 4.0), NOAA NEXRAD via the [Iowa Environmental Mesonet](https://mesonet.agron.iastate.edu) (US)
- Place search: [Open-Meteo](https://open-meteo.com) geocoding (GeoNames, CC BY 4.0) and [Kartverket](https://www.kartverket.no) stedsnavn (Norway)
- Place names for GPS: Kartverket, and [OpenStreetMap Nominatim](https://nominatim.org) outside Norway
- Map: [Natural Earth](https://www.naturalearthdata.com) 1:10m (public domain) and GeoNames towns

## Building

The tool lives in [`yr/`](yr) (the code's old working name), and its [README](yr/README.md) explains how everything works. It is built on the [Light SDK](https://github.com/lightphone/light-sdk); this repository is a copy of the SDK with the tool added. The SDK's own README is in [LIGHT-SDK.md](LIGHT-SDK.md).

Emulator (the LightOS emulator, see LIGHT-SDK.md):

```bash
./gradlew :yr:installDebug -DlightSdk.allowAltServerPackage=true
```

Tests: `./gradlew :yr:testDebugUnitTest`

For a real Light Phone III, set `serverPackage = "com.lightos"` in [`yr/lighttool.toml`](yr/lighttool.toml).

## License

The Light SDK is © The Light Phone, MIT licensed ([LICENSE](LICENSE)).
