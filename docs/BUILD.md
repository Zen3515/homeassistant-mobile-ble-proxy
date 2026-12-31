# Build and release

## Build locally

Use the project’s Gradle wrapper and an Android SDK with platform 36.1. Set `JAVA_HOME` to a JDK (17 or newer to launch Gradle). The checked-in Gradle daemon configuration requests JDK 21.

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:lintRelease
./gradlew :app:assembleDebug :app:assembleRelease
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

With an emulator running or a phone connected, run `./gradlew :app:connectedDebugAndroidTest` to exercise the UI, configuration storage and proxy identity. The Quick Settings tile requires API 24 or newer for an end-to-end test.

## Android compatibility

The APK supports Android 5.0 (API 21) and later. Android 5.0 provides the BLE scanner and advertiser APIs used by the proxy. Older phones start the service from the dashboard. Android 6 adds runtime permissions and battery optimization settings. Android 7 adds the Quick Settings tile.

The Android 5.0 and 6.0 emulator checks covered starting and stopping the foreground service from the dashboard and connecting an encrypted ESPHome client to read device information. Testing whether a particular peripheral can advertise, pair, or transfer data requires a phone with a Bluetooth LE radio.

The first release set the installation minimum to Android 7.0 (API 24). The Quick Settings tile arrived later and uses the platform’s API 24 tile service. The oldest public report confirming that the proxy works is for Android 8.1. A separate user reported running it on a Moto G6 with Android 9. [Original build configuration](https://github.com/Zen3515/homeassistant-mobile-ble-proxy/blob/ea70831a3abf0729db3f21f316db67520e14e8f2/app/build.gradle.kts#L43) · [Android 8.1 report](https://github.com/Zen3515/homeassistant-mobile-ble-proxy/issues/1#issuecomment-4500901749) · [Moto G6 report](https://community.home-assistant.io/t/995158/14).

## Build a release APK

Use `./gradlew :app:assembleRelease` to build with the project's default version. To override the version fields for a specific release, pass both Gradle properties.

```bash
./gradlew :app:assembleRelease \
  -PreleaseVersionName=2026.0.3 \
  -PreleaseVersionCode=20260003
```

For a signed local release, supply `ANDROID_RELEASE_STORE_FILE`, `ANDROID_RELEASE_STORE_PASSWORD`, `ANDROID_RELEASE_KEY_ALIAS` and `ANDROID_RELEASE_KEY_PASSWORD` in the build environment. The release output is in `app/build/outputs/apk/release/`.

## Publish a GitHub release

The [release workflow](../.github/workflows/release.yml) runs when a `vYYYY.M.P` tag is pushed. For example, `v2026.0.3` produces version name `2026.0.3` and version code `20260003`. The workflow attaches the signed APK, its SHA-256 checksum and `version.txt` to a GitHub prerelease.

Configure these GitHub Actions repository secrets before tagging a release.

| Secret                            | Value                                   |
| --------------------------------- | --------------------------------------- |
| `ANDROID_RELEASE_KEYSTORE_BASE64` | Base64-encoded Android release keystore |
| `ANDROID_RELEASE_STORE_PASSWORD`  | Keystore password                       |
| `ANDROID_RELEASE_KEY_ALIAS`       | Signing key alias                       |
| `ANDROID_RELEASE_KEY_PASSWORD`    | Signing key password                    |

To encode an existing keystore on Linux, run the following outside the repository and use the resulting file for the Base64 secret.

```bash
base64 -w 0 android-release.jks > android-release.jks.base64
```

## Prepare a release for F-Droid

Before tagging, update the [English store listing](../fastlane/metadata/android/en-US/) and add release notes in `changelogs/<versionCode>.txt` (up to 500 characters). F-Droid reads these files from the commit it builds.

The workflow generates `version.txt` from the same values passed to Gradle. Here is the file for `v2026.12.6`.

```text
versionName=2026.12.6
versionCode=20261206
```

Before promoting the prerelease, check that all three assets are present. Keep the APK filename and the two field names in `version.txt` unchanged. F-Droid reads [the latest stable release’s version.txt](https://github.com/Zen3515/homeassistant-mobile-ble-proxy/releases/latest/download/version.txt), so prereleases do not trigger updates.

After promoting a release to stable, run the following in the `fdroiddata` checkout with [fdroidserver](https://gitlab.com/fdroid/fdroidserver) installed. Use `--allow-dirty` only when the pending change is your own packaging recipe.

```bash
id=com.zen3515.homeassistant_mobile_ble_proxy
fdroid checkupdates --auto --allow-dirty "$id"
```

For the initial submission, keep only the newest entry under `Builds` and verify that its full commit hash matches the stable tag. Then run the packaging checks.

```bash
fdroid rewritemeta "$id"
fdroid lint "$id"
python3 tools/check-fastlane.py "$id"
fdroid build --test --latest --scan-binary "$id"
code=$(awk '/^CurrentVersionCode: / {print $2}' "metadata/$id.yml")
fdroid scanner --exit-code "tmp/binaries/${id}_${code}.binary.apk"
```

Check the listing report for errors and verify that the build matched the signed GitHub APK and its allowed signer. F-Droid uses the public signing certificate for verification. Keep the private signing key in the existing release workflow.
