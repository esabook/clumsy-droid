# Build & install

[English](install.md) · **Bahasa Indonesia**

APK siap pasang (Android 8.0+) ada di [Releases](https://github.com/esabook/clumsy-droid/releases/latest):

```sh
curl -fsSL -o clumsy.apk https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk
adb install -r clumsy.apk
```

Atau build sendiri:

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest   # unit test pipeline, filter, parser kontrol, paket IPv4/IPv6, skenario
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest   # uji UI di satu perangkat atau emulator
```

Butuh Android SDK 37 (compileSdk), JDK 17+. minSdk 26.

Build release (`./gradlew assembleRelease`) ditandatangani dengan key yang disebut di
`keystore.properties` di root repo (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). File itu
dan keystore-nya di-ignore git. Tanpa keduanya, APK release tidak ditandatangani.
Aplikasi memakai izin `QUERY_ALL_PACKAGES` agar layar Target bisa menampilkan semua aplikasi yang punya
akses internet, termasuk aplikasi sistem. Izin ini membuat aplikasi tidak cocok untuk Play Store,
tapi tidak masalah untuk tool pengujian internal.
