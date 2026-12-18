# Install & build

**English** · [Bahasa Indonesia](install.id.md)

A ready-to-install APK (Android 8.0+) is on [Releases](https://github.com/esabook/clumsy-droid/releases/latest):

```sh
curl -fsSL -o clumsy.apk https://github.com/esabook/clumsy-droid/releases/latest/download/clumsy.apk
adb install -r clumsy.apk
```

Or build it yourself:

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest   # unit tests: pipeline, filter, control parser, IPv4/IPv6 packets, scenarios
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest   # UI tests on one device or emulator
```

Needs Android SDK 37 (compileSdk) and JDK 17+; minSdk is 26.

Release builds (`./gradlew assembleRelease`) are signed with the key named in `keystore.properties`
at the repo root (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). That file and the
keystore are git-ignored. Without them the release APK is left unsigned.

The app uses the `QUERY_ALL_PACKAGES` permission so the Target screen can list every app with
internet access, system apps included. That rules out the Play Store, but is fine for an internal
testing tool.
