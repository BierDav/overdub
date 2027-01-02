# Update Android development builds

Install a debug APK once. Later the app can download and install its own upgrades, including changes to native libraries and Android permissions. You can use this without the Play Store, a running development computer or an Overdub server.

Use a separate application ID such as `com.example.shop.dev`, a persistent development signing keystore and a separate Overdub key. Machines usually have different default debug keystores. Keep both private keys in CI. Anyone with the APK can read the address of the feed. Keep confidential builds on a private network.

This page is about debug builds in an app of their own. [Tracks](tracks.md) use the same feed for the release app, and switch between Main and branches there.

## In the app

Run `overdub keygen --one dev.key` once. In the **Android application module**, next to the Android application and Kotlin Compose plugins, add the following. Use the same version as the other Overdub modules.

```kotlin
plugins { id("at.quickme.overdub.apk") version "0.1.0-beta.11" }

overdubApk {
    server = "https://example.org/builds"
    publicKey = "…" // the public key that keygen printed
    channel = "development" // default
}
```

This configures the debug build type, including its manifest and dependencies. Put the following in `src/debug`, outside the part of the UI that gets replaced. Android 8 (API 26) or newer is required.

```kotlin
import at.quickme.overdub.android.OverdubUpdateDialog
import at.quickme.overdub.android.rememberApkUpdates
import at.quickme.overdub.dev.OverdubDev

val updates = rememberApkUpdates(safeToInstall = !hasUnsavedChanges)
OverdubDev(OverdubApp, server = selectedLink, onStatus = updates::onStatus) { App() }
OverdubUpdateDialog(updates)
```

To use hot reload, also declare `debugImplementation("at.quickme.overdub:overdub-dev:0.1.0-beta.11")` explicitly. Only that dependency enables the checkout key and embedded inventories. Without hot reload, omit the `OverdubDev` wrapper and call `App()` directly. The updater checks on foreground entry at most once every 15 minutes. A native incompatibility triggers an earlier check. It can only offer what was published for this channel. Keep the channel aligned with the checkout your testers use. When the OS replaces the app, open it again.

The default asks before downloading. Set `automatic = true` to download automatically and request unattended installation when the app is ready. Allow installation from this source in Android settings when prompted. On Android 12 and newer, [eligible self-updates](https://developer.android.com/reference/android/content/pm/PackageInstaller.SessionParams#setRequireUserAction(int)) can finish without another confirmation. The OS may still ask.

For custom UI use `ApkUpdates.get(applicationContext)` and collect its `state`. Call `foreground(safeToInstall, groups)` on resume and when readiness changes, and `background()` on pause. Call `download()`, `approve(activity)` or `dismiss()` for the corresponding states. `checkForUpdates(manual = true)` lets a user reconsider a declined or failed version. An interrupted attempt is never silently repeated. A retry can reuse a verified download in the same process.

## In CI

Increment `versionCode` for every publication. Build a single, signed, debuggable APK of at most 512 MiB. Keep the same Android signer across versions.

```sh
./gradlew :androidApp:assembleDebug
overdub publish-apk androidApp/build/outputs/apk/debug/androidApp-debug.apk \
    --key dev.key --channel development --notes "New camera integration" --to public/
```

Serve `public/` at the configured HTTPS address. Upload the immutable `apk/<applicationId>/<channel>/<sha256>.apk` first and replace `latest` last. Allow revalidation of `latest`. It contains signed JSON inside Overdub's binary envelope. `--build-id` optionally records the Overdub host ID for your UI. The Android version code decides upgrade order.

Two other ways to deliver the same build are available.

- **Live host.** Use the trusted `overdub://dev/…` link of the checkout as the configured server. Run `overdub dev --apk-feed public/apk/com.example.shop.dev/development`. This shares one directory with anyone who knows the link and feed. Selecting another preview in the app leaves the installed APK settings intact.
- **Rollouts.** Use `--server https://overdub.example.org/shop-dev` instead of `--to public/` and set the same address in the app. Follow the [server setup](../server/README.md#use-it-in-an-app) for tokens, GitHub Actions and the public key. Use separate server apps for independently active channels or patch rollouts. Pass `groups = setOf("staff")` to `rememberApkUpdates` for a staff rollout. The console counts a successful upgrade on the next foreground check. Pausing stops new offers. Repair a bad APK by publishing a higher version. Keep an install link handy if the app can no longer start.

## Optional Shizuku installer

Overdub 0.1.0-beta.5 includes Shizuku support in the development app. To build from a checkout, include the Overdub build in the Android project, omit the plugin version and pass `-Poverdub.android=true`.

Add `shizuku = true` to the `overdubApk` block and rebuild the development app. The plugin adds the Shizuku integration only to debug builds. You need [Shizuku](https://shizuku.rikka.app/guide/setup/) running on the device. Shizuku started via ADB may need restarting after reboot.

**Beta.5 test coverage.** On Android 17 we verified the signed download and fallback to Android confirmation. We simulated a Shizuku permission response while the app was paused. An end-to-end upgrade with a live, authorized Shizuku service remains unverified.

**Only enable this for trusted development builds.** A Shizuku grant gives elevated privileges to the entire app, including any code it runs from a live preview. Leave this option off if you share previews with people whose code you would not run with these privileges.

When an upgrade is ready, choose **Authorize** in the app and grant Shizuku permission to the development app. On supported devices subsequent updates can install without another prompt. Choose **Use Android installer** for ordinary confirmation instead. If Shizuku is offline or authorization fails, Android handles the installation. Revoke access in Shizuku.

If you supply your own UI, handle `ApkUpdateState.AwaitingShizuku` by offering `authorizeShizuku()`, `useAndroidInstaller()` and `dismiss()`. Ask for permission only in response to a user action.

**Migrating from beta.4.** Remove `installerCertificate` and upgrade the plugin and libraries together. The old companion's permission does not transfer. After migrating all your apps, revoke its grant and uninstall Overdub Installer.

See [ADR 0017](decisions/0017-android-development-builds.md) for the trust boundaries and [testing](testing.md#android-development-apks) for the sample.
