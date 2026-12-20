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
./gradlew testDebugUnitTest   # unit test filter, parser kontrol, laporan, skenario
(cd rust/clumsy-core && cargo test)   # engine: pipeline, stack TCP/UDP, paket IPv4/IPv6
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest   # uji UI di satu perangkat atau emulator
```

Butuh Android SDK 37 (compileSdk), NDK 28.2.13676358, JDK 17+, dan Rust (stable) dengan
[cargo-ndk](https://github.com/bbqsrc/cargo-ndk) serta target Android-nya. minSdk 26:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
```

Build release (`./gradlew assembleRelease`) ditandatangani dengan key yang disebut di
`keystore.properties` di root repo (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). File itu
dan keystore-nya di-ignore git. Tanpa keduanya, APK release tidak ditandatangani.
Aplikasi memakai izin `QUERY_ALL_PACKAGES` agar layar Target bisa menampilkan semua aplikasi yang punya
akses internet, termasuk aplikasi sistem. Izin ini membuat aplikasi tidak cocok untuk Play Store,
tapi tidak masalah untuk tool pengujian internal.
