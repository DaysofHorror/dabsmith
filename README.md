# Dabsmith: DAB coverage wherever you are

An Android app (Bedroom Code Studios) that shows predicted DAB radio coverage at your GPS position,
maps it around you, warns you before you drive into a dead zone, and learns from what your car actually hears.

## Screens
- **Now**: big signal readout for any DAB (or the station you track), stations/multiplexes usable here,
  a strip showing the road ahead, a dead-zone warning, Clear / Breaking up / Lost log buttons, drive mode,
  and every multiplex in range with its stations (tap a station to track it).
- **Map**: OpenStreetMap with a coverage heat-map for the tracked station or any DAB, the transmitters in view
  (tap for multiplexes and power) and your logged reception spots.
- **Log**: your reception reports and the correction learned from them.
- **Settings**: Ofcom data (update / import), area type, manual calibration, spoken warnings, keep screen on.

## How it works
On first launch the app downloads Ofcom's *TxParams DAB* file (every UK DAB transmitter: site, multiplex,
power, mast height, directional pattern, stations) and refreshes it every 30 days. It estimates the field
strength from each mast with the Okumura–Hata model (capped at free-space level), combines masts on the same
multiplex, and grades it Strong ≥58, Good ≥50, Patchy ≥42 dBµV/m, otherwise No signal. It doesn't model
individual hills, so your reception log is used to correct it (median of your reports, after 3 or more).

Drive mode runs as a foreground service with a notification (with Lost / Clear / Stop buttons) and speaks a
warning about 2.5 minutes before a predicted drop, looking along your current heading.

## Build
Push this folder to a GitHub repo; the workflow in `.github/workflows/build.yml` builds
`app-debug.apk` and attaches it to the run as the `dabsmith-debug-apk` artifact. Or open the folder in
Android Studio (JDK 17, Android SDK 35) and run it.

Map © OpenStreetMap contributors · Transmitter data © Ofcom.
