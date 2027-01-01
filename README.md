# Vesta for Android

Vesta is the native Android client for [Hestia](https://github.com/mateusz-klatt/hestia), alongside [Vesta for iOS](https://github.com/mateusz-klatt/vesta).

The Android 17 receipt pilot takes a photo or opens one from the system photo picker. A bundled Latin ML Kit model recognizes text locally, including Polish, and the app shows that text for inspection. Temporary camera captures are removed after the scan or cancellation. The app also reclaims abandoned captures when it next opens after a process interruption.

## Build

Install Android SDK Platform 37.2 and use a JDK supported by Android Gradle Plugin, such as JDK 21 or the bundled runtime in current Android Studio. Set `ANDROID_HOME` to the SDK location.

```sh
./gradlew :app:lintDebug :app:testDebugUnitTest :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

With an Android 17 emulator or device connected, run `./gradlew :app:connectedDebugAndroidTest` to check the bundled OCR, Android Keystore storage, and installation session recovery on a fresh startup. CI runs the same tests on an emulator in its `Device tests` job.

Debug builds also trust user-installed CAs, so they can reach a local Hestia devstack over HTTPS such as `https://localhost:8443`; release builds trust only system CAs. On the emulator, run `adb reverse tcp:8443 tcp:8443`, push the dev CA certificate with `adb push dev-ca.crt /sdcard/Download/`, and install it from Settings > Security & privacy > More security settings > Encryption & credentials > Install a certificate > CA certificate. The dev server certificate must name the host the app connects to, such as `localhost` or `hestia.example.test`.

A verified installation login is restored from Android Keystore-encrypted, no-backup storage. The app verifies the stored bearer and account with Hestia before opening Home. If verification is temporarily unavailable, use Try again on the connection screen. A pending sign-out or Change Server action blocks automatic restoration and can be retried after restart.

## CI sideloads

Use the `vesta-debug` artifact for a standard debug sideload. Its version name ends with the commit it was built from, such as `2.6.0-0123abcd`; for a pull request that is GitHub's test merge commit. To update an existing fleet-signed installation in place, download the `vesta-fleet` artifact, extract it, and run `adb install -r vesta-fleet.apk`.

The `fleet-apk` CI job signs `vesta-debug` and publishes `vesta-fleet` after a successful build on pushes to `master`. Configure the `fleet-sideload` GitHub Actions environment to allow deployments from `master` only and store `FLEET_SIDELOAD_KEYSTORE_B64`, `FLEET_SIDELOAD_STORE_PASSWORD`, `FLEET_SIDELOAD_KEY_ALIAS`, and `FLEET_SIDELOAD_KEY_PASSWORD` there. If any secret is missing, the job succeeds without publishing a fleet APK.

## Hestia connection contract

[`contracts/hestia-connection.openapi.json`](contracts/hestia-connection.openapi.json) pins the OpenAPI schemas for login, QR sign-in, session identity, discovery, events, device control, and logout. The app uses the unversioned HTTP contract for these operations. The Rooms screen reads the discovery snapshot and refreshes it when the event stream connects or reports a change. It can switch supported lights and plugs when the session permits it. Away-alarm paths from Hestia 0.103.0, the account balances from 0.110.0 and leaving a member out of the alarm (since 0.104.0) are pinned as additions only; the earlier operations stay on the commit that first pinned them. So the pinned alarm status has no `uncounted_members` and doesn't name `member_not_counted` among the values of `auto_idle_reason`; the app reads both since 0.104.0. The pin records every source commit and the SHA-256 of each OpenAPI file. Run the following from the Android checkout with Hestia checked out alongside it.

```sh
revision=6c5a13da78685e5f869ad1649b3db8dc19dbfee6
alarm_revision=69a8fe2628ae92467e7c12b94fd50a179ffdc9bc
money_revision=21efb07fc9f3c548e1af593cefeae8d183d22d6b
members_revision=21efb07fc9f3c548e1af593cefeae8d183d22d6b
schema=$(mktemp)
alarm_schema=$(mktemp)
money_schema=$(mktemp)
members_schema=$(mktemp)
git -C ../hestia show "${revision}:docs/api/openapi.json" > "$schema"
git -C ../hestia show "${alarm_revision}:docs/api/openapi.json" > "$alarm_schema"
git -C ../hestia show "${money_revision}:docs/api/openapi.json" > "$money_schema"
git -C ../hestia show "${members_revision}:docs/api/openapi.json" > "$members_schema"
python3 scripts/hestia_contract.py "$schema" --revision "$revision" \
  --alarm-source "$alarm_schema" --alarm-revision "$alarm_revision" \
  --money-source "$money_schema" --money-revision "$money_revision" \
  --members-source "$members_schema" --members-revision "$members_revision" --check
```

Omit `--check` to regenerate the subset when adopting a reviewed Hestia revision. CI runs the same check against the exact upstream commits recorded in the subset. Compatibility with a newer server needs separate tests against the contract of each platform's last published client. Android 0.1.0 is an offline OCR pilot. Its released API baseline starts with the first published networked client.

Home and away for the away alarm are described in [PRIVACY.md](PRIVACY.md). The phone stores the home coordinate locally and reports only `home` or `away`.

## Alarm push (FCM)

Alarm notifications use Firebase Cloud Messaging (project `vesta-push`). The client configuration file, `app/google-services.json`, is gitignored and must never be committed. When it is present, the build reads the Android client for `ie.klatt.vesta` from it into `BuildConfig` and the app starts Firebase itself. No google-services Gradle plugin is used. Without the file, CI, SonarCloud and fresh checkouts still build. Settings then says that alarm notifications aren't available in this version of the app. The signed `vesta-fleet` package from CI is such a build, so don't install it on a phone that needs alarm notifications.
