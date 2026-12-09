# Vær

Weather for the Light Phone III, drawn in dots.

<p>
  <img src="tool/docs/today.png" width="270" alt="Today in Vesterålen: 4°, feels like −2°, wind 9 m/s, 0.3 mm of rain, and a dotted rain chart for the next 90 minutes">
  <img src="tool/docs/week.png" width="270" alt="The week in Vesterålen: seven days, each with a small dotted icon, the wind and the temperature">
  <img src="tool/docs/map.png" width="270" alt="The rain radar around Vesterålen: showers as clusters of dots over a dotted coastline">
</p>

Vær (Norwegian for *weather*) tells you what you need and then gets out of the way: how warm it is, whether it's going to rain, and what the week looks like. Everything is black and white. The only pictures are made of dots — the clouds, the sun (or the moon at night, or half a sun on the horizon in polar night), the rain coming down, the coastline on the map — in the same dithered style as an old newspaper photo or a pixel screen.

## The scroll wheel

Vær is made for the Light Phone's wheel.

- On **Today**, turn it to slide the rain chart along: see when the shower arrives, or when it's over.
- On the **Map**, turn it to move the rain radar back and forth in time, from an hour and a half ago to an hour and a half ahead. Watch the rain come in over the coast.

You can also drag with a finger, and tap the map to play the rain as a little film.

## What's in it

- **Today**: the temperature, how it feels, the wind, the rain, and a dotted chart of rain for the next 90 minutes.
- **Week**: seven days at a glance. Tap a day to see it hour by hour.
- **Map**: the rain radar around you. Double-tap to switch between three ways of drawing the rain, from coarse dots to a fine halftone.
- **Places**: tap the name at the top to search for a place anywhere in the world (typos are fine), or let the phone find where you are.

Forecasts work everywhere. The radar covers the Nordic countries, most of Europe and the United States.

## Privacy

No account, no tracking, no ads. Your position goes to the weather services to get the forecast and to name the place; what you search for goes to the place search. Nothing else leaves the phone.

## Thanks

Weather and Nordic radar from [MET Norway](https://api.met.no), European radar from [EUMETNET OPERA](https://www.eumetnet.eu/opera), US radar from NOAA via the [Iowa Environmental Mesonet](https://mesonet.agron.iastate.edu), place search from [Open-Meteo](https://open-meteo.com) and [Kartverket](https://www.kartverket.no), place names from [OpenStreetMap](https://www.openstreetmap.org), and the map from [Natural Earth](https://www.naturalearthdata.com) and [GeoNames](https://www.geonames.org).

## For developers

Vær lives in [`tool/`](tool), built on the [Light SDK](https://github.com/lightphone/light-sdk) (the SDK's own README is in [LIGHT-SDK.md](LIGHT-SDK.md)). [`tool/README.md`](tool/README.md) explains how it works.

For the LightOS emulator, set `serverPackage = "com.thelightphone.sdk.emulator"` in [`tool/lighttool.toml`](tool/lighttool.toml), then:

```bash
./gradlew :tool:installDebug -DlightSdk.allowAltServerPackage=true
```

Tests: `./gradlew :tool:testDebugUnitTest`

The Light SDK is © The Light Phone, MIT licensed ([LICENSE](LICENSE)).
