# Vesta for Android

Vesta is the native Android client for [Hestia](https://github.com/mateusz-klatt/hestia), alongside [Vesta for iOS](https://github.com/mateusz-klatt/vesta).

The Android 17 receipt pilot takes a photo or opens one from the system photo picker. A bundled Latin ML Kit model recognizes text locally, including Polish, and the app shows that text for inspection. Temporary camera captures are removed after the scan or cancellation. The app also reclaims abandoned captures when it next opens after a process interruption.

## Build

Install Android SDK Platform 37.2 and use a JDK supported by Android Gradle Plugin, such as JDK 21 or the bundled runtime in current Android Studio. Set `ANDROID_HOME` to the SDK location.

```sh
./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

With an Android 17 device connected, run `./gradlew :app:connectedDebugAndroidTest` to check the bundled OCR on a synthetic receipt.
