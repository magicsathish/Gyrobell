# Gyro Hanging Bell (v1.1.0)

Interactive Three.js 3D Hollow Hanging Bell with coupled pendulum physics, independent inner clapper, and dual Web HTTPS + Native Android Gyro support.

- **Web (GitHub Pages):** Served from root `index.html` over HTTPS (`DeviceOrientationEvent` + `DeviceMotionEvent` shake detection).
- **Android APK:** Built via `universal-auto-unzip-and-build-apk_v2.0.0.yml` using `WebViewAssetLoader` + `TiltEngine.kt` (`GAME_ROTATION_VECTOR` -> `ROTATION_VECTOR` -> `GRAVITY` -> `ACCELEROMETER`).
- **Package ID:** `com.magicsathish.gyrohangingbell`
- **Version:** `1.1.0` (`versionCode 2`)
