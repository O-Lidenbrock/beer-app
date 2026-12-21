# Virtual Beer

A full-screen Android (Kotlin + Jetpack Compose) app that renders a backlit glass of beer with rising CO2 bubbles, a creamy foam head, glass condensation droplets, and damped-spring liquid physics driven by the device's gravity sensor.

## Controls
- **Tilt phone (>42°):** Drink the beer.
- **Double-tap (or single-tap when empty):** Refill the glass.

## Automated Builds
Pushing to `main` (or triggering `Build Debug APK` manually in the Actions tab) builds `app-debug.apk` and publishes it to the rolling `prerelease-latest` GitHub Release.