# Vær

Weather tool for the Light Phone III.

<p>
  <img src="tool/docs/today.png" width="270" alt="Today in Vesterålen: 4°, feels like −2°, wind 9 m/s, 0.3 mm of rain, and a dotted rain chart for the next 90 minutes">
  <img src="tool/docs/week.png" width="270" alt="The week in Vesterålen: seven days, each with a small dotted icon, the wind and the temperature">
  <img src="tool/docs/map.png" width="270" alt="The rain radar around Vesterålen: showers as clusters of dots over a dotted coastline">
</p>

Vær (Norwegian for *weather*) is a simple tool for checking for the weather the next 90 minutes (and beyond, scroll the wheel to see more). There is a radar map showing precipitation. Scroll the wheel to play the animation! 

## What's in it

- **Today**: temperature, wind and a dotted chart of precipitation for the next 90 minutes (and beyond if you scroll the wheel). Tap the weather icon to get a rain or snow effect (if there is rain or snow).
- **Week**: seven days at a glance. Tap a day to see it hour by hour.
- **Map**: the rain radar around you. Tap to auto-play the animation or use to scroll wheel to play. Double-tap to switch between three modes, from coarse dots 1 fps to a fine halftone playing at 14 fps.
- **Places**: tap the name at the top to search for a place anywhere in the world (typos are fine), or let the phone find where you are.

Forecasts work most places. The radar covers the Nordic countries, most of Europe and the United States.

## Privacy

No account, no tracking, no ads. Your position goes to the weather services to get the forecast and to name the place; what you search for goes to the place search. Nothing else leaves the phone.

## Thanks

Weather and Nordic radar from [MET Norway](https://api.met.no), European radar from [EUMETNET OPERA](https://www.eumetnet.eu/opera), US radar from NOAA via the [Iowa Environmental Mesonet](https://mesonet.agron.iastate.edu), place search from [Open-Meteo](https://open-meteo.com) and [Kartverket](https://www.kartverket.no), place names from [OpenStreetMap](https://www.openstreetmap.org), and the map from [Natural Earth](https://www.naturalearthdata.com) and [GeoNames](https://www.geonames.org).

## For developers

Vær lives in [`tool/`](tool), built on the [Light SDK](https://github.com/lightphone/light-sdk) (the SDK's own README is in [LIGHT-SDK.md](LIGHT-SDK.md)). [`tool/README.md`](tool/README.md) explains how it works. I am not a developer, just a guy using Claude Code.

For the LightOS emulator, set `serverPackage = "com.thelightphone.sdk.emulator"` in [`tool/lighttool.toml`](tool/lighttool.toml), then:

```bash
./gradlew :tool:installDebug -DlightSdk.allowAltServerPackage=true
```

Tests: `./gradlew :tool:testDebugUnitTest`

The Light SDK is © The Light Phone, MIT licensed ([LICENSE](LICENSE)).
