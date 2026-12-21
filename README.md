# Virtual Root Beer

A full-screen Android (Kotlin + Jetpack Compose) app that renders a cold glass of root beer with animated carbonation, a creamy foam head, condensation, and gravity-driven sloshing and pouring.

## Controls
- **Tilt phone until liquid reaches the top edge:** Pour the root beer; more tilt pours faster.
- **Tap while there's root beer:** Drop in another oversized vanilla scoop and fizz up bubbles.
- **Double-tap (or single-tap when empty):** Refill the glass.

## Automated Builds
Pushing to `main` (or triggering `Build Debug APK` manually in the Actions tab) builds `app-debug.apk` and publishes it to the rolling `prerelease-latest` GitHub Release.