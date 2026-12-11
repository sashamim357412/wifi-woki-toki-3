# WiFi Walkie-Talkie 2.2

Android project for local group voice, text and image sharing.

## Build

Open this folder in Android Studio and let Gradle sync. Build with **Build > Build Bundle(s) / APK(s) > Build APK(s)**.

- Minimum Android: 6.0 (API 23)
- Target SDK: 34
- Java/Kotlin: 17

## Important permissions

Grant Microphone permission when asked. On Android 13+, also grant nearby-device permissions when prompted. The foreground voice service is started only after microphone permission is granted, which avoids Android 14+ microphone foreground-service startup restrictions.

## Local network note

The current local UDP mode is intended for devices on the same Wi-Fi network/hotspot. Some hotspots enable client isolation, which prevents devices from communicating. Bluetooth/Nearby discovery depends on Android permissions and Google Play services. Internet relay mode is not implemented in this build.
