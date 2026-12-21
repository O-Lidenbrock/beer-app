# Virtual Root Beer

A full-screen Android (Kotlin + Jetpack Compose) app that renders a cold glass of root beer with animated carbonation, a creamy foam head, condensation, and gravity-driven sloshing and pouring.

## Controls
- **Tilt phone (>42°):** Pour the root beer; pouring speeds up as it reaches the rim.
- **Tap while there's root beer:** Drop in a vanilla scoop and fizz up bubbles.
- **Double-tap (or single-tap when empty):** Refill the glass.

## Automated Builds
Pushing to `main` (or triggering `Build Debug APK` manually in the Actions tab) builds `app-debug.apk` and publishes it to the rolling `prerelease-latest` GitHub Release.