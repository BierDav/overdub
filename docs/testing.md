# Tests

An update has to behave exactly like a new native version. These are the tests that check it, from small to large:

| Command | What it does | Time |
| --- | --- | --- |
| `./gradlew :overdub-compiler:test` | Builds small apps, updates them, and compares the result with a native build of the new version. Also apps of several modules, refused updates, images, fonts and files, hot reload with a real Compose runtime, and R8. `ChangesTest` is the largest part: it tries about 40 kinds of change in a module at every place that this module can have in an app, also next to Java code and modules without the plugin. The only right results are "the same as a new version" and "refused". | 2 to 3 min |
| `./gradlew :overdub-compiler:conformanceTest` | Runs the tests of the Kotlin compiler three times: without Overdub, as a store build, and completely interpreted ([ADR 0004](decisions/0004-kotlins-own-tests.md)). Programs of two modules are compiled as two, among them those for inline functions. | 3 min on a fast laptop |
| `./gradlew :overdub-runtime:allTests` | Loading, signatures, damaged files and going back to an older update, on the JVM and as machine code. The latter needs a Mac and includes the iOS Simulator. | under 1 min |
| `./gradlew :overdub-gradle-plugin:test` | A project of its own uses the published plugin: store build, `overdubRelease`, update, start with the update. The same with an app of four modules. Then updates that crash, hang and repair, published with `overdub` and downloaded from a web server, with a process for every start. An app with images, fonts and files draws them without a window, and the test compares the colours: with an update, with another one, and after going back. On a Mac all of it also as an executable, together with hot reload through the real `overdub dev`. The repository it uses is the one of a release, and has to have what Maven Central asks for. | 2 to 4 min |
| `cd server && ./gradlew :backend:test -Pconsole=off` | The [deployment server](../server/README.md) over HTTP: steps, limits, groups, signals, taking back, messages, rights and sign-in, one rollout with the real command line and runtime, and the loss of the computer and the server with only a backup and the codes left. With `OVERDUB_TEST_DATABASE` also against PostgreSQL. | under 1 min |
| `server/try-image.sh <image>` | Starts the image of the server and looks at it from outside: health, console, sign-in, data after a new container, and its end. Needs Docker. CI does it on amd64 and on arm64. | seconds |
| `./gradlew :overdub-cli:test :overdub-dev:jvmTest` | Every command, and both ends of hot reload over iroh: who gets which update, the key, and the cable to Android devices, also after it was pulled out. Without any other computer. | seconds |
| `./gradlew :overdub-gradle-plugin:test --tests '*UpdateCommandTest*'` | A part of the tests of the plugin: `overdub update` for two releases and for an app of two modules, with good and refused updates and code that does not compile. | 1 to 2 min |
| `python3 scripts/test-incremental.py [2.4.21]` | Checks that the first dev build compiles each module once, then compares successive JVM dev updates byte for byte against a separate full build after each edit, revert, failed compilation and cache loss. Includes remembered values behind an edited function and overload selection across files and modules when a generic return type, getter, annotation or nullability changes. | several minutes |
| `python3 scripts/test-release.py` | Checks that prereleases stop before Central credentials are read and verifies the ZIPs and version tags in a temporary local registry. Requires crane, zip and jq. | seconds |

`python3 scripts/test-changelog.py` joins changelog files in a temporary folder.

The times are from an Apple laptop with a warm Gradle daemon.

## Running a CI job locally

The commands above run the full suites for your platform. To repeat one job, copy its Gradle tasks and properties from [CI](../.github/workflows/ci.yml). For example, run `./gradlew :overdub-gradle-plugin:test -Poverdub.pluginTests=updates` for the update commands. The `other` groups include any new compiler or plugin test class until you assign it to a group.

Linux runs the portable plugin tests. Five Mac jobs, as many as GitHub runs at the same time, build the iOS sample, run both Compose resource executables, check several modules and the Apple publications, and link an app with both [Kotlin compilers](kotlin-versions.md). Tag each new Mac-only test with `apple-resources`, `apple-modules`, `apple-apps` or `apple-kotlin24` alongside `@EnabledOnOs(OS.MAC)`. The log of each job has the time of every test, so choose the one with the most room. Only Native modules builds the iOS files of Overdub for its tests. The others leave them out with `-Poverdub.apple=macos`.

A draft pull request runs everything except the five Mac jobs, and its `Verify` fails on purpose, so that it never looks ready to merge. Marking it as ready starts the complete run, and only that one counts for a merge. Keep a pull request a draft until it is reviewed and next in line, because all of them share the five Macs.

Several pull requests that build on each other are merged as a train. Mark only the last one as ready. Its complete run counts for all below it, as long as nothing else is merged in between. Then mark and merge them in order; a merge cancels the run that marking started. After a push, wait until its run shows up before you mark a pull request as ready. In the same second, GitHub may start only the run of the draft. `Verify` then says "Still a draft"; turn it into a draft and mark it again. At the end, `git rev-parse main^{tree}` has to be the same as for the tested commit.

CI should answer in five minutes ([ADR 0021](decisions/0021-one-cache-for-ci.md)). All jobs read the caches that [`cache.yml`](../.github/workflows/cache.yml) writes on `main`. In the log of a job, `FROM-CACHE` marks what was not compiled again. If a group of tests takes much longer than the others, move a class to another group in the build file of its module.

The jobs use Google's Maven Central mirror because Central rate-limited the parallel builds. Gradle TestKit shares the runner's Gradle home, so the generated apps use the same mirror and cache. Plugin tests run in pairs, except on a Mac. Give each test an app folder of its own.

The two conformance jobs split whole compilation batches between them. Each checks its own failures against the same list. Run without `-Poverdub.conformance.shard` for a single report covering every program. The `Verify` check requires lint and every other job to pass.

## DotKt on .NET 10

Follow the [DotKt build and test instructions](../modules/dotkt/README.md). The platform tests exercise arithmetic, overflow, cache isolation and fallback. The integration test compares a signed update with an independent build across process restarts. On CoreCLR, set `OVERDUB_CHECK_JIT=1` to check the generated machine code with runtime diagnostics.

## The public API

What apps and build files are compiled against is written down in `modules/*/api`. `./gradlew :overdub-gradle-plugin:checkKotlinAbi` compares it, and on a Mac `./gradlew :overdub-runtime:checkKotlinAbi`. After a change on purpose, run `updateKotlinAbi` of the same module and put the difference into [the changelog](../changelog/README.md). What has `@OverdubInternalApi` is not in there.

A change in how a start counts needs a look at a real phone or an emulator, because no test on the JVM has the main thread of Android: wake the app up without its UI twice while a new update runs, and check that it is still there.

## Which one do I need?

- **Code generator, bridges, interpreter or opcodes:** `:overdub-compiler:test` **and** `conformanceTest`.
- **`OtherPlugin.kt`, or anything that writes lines into the manifest:** also `:overdub-compiler:test -Poverdub.otherPlugin=true --tests '*PatchTest*' --tests '*ModulesTest*'`. There, a plugin with other hashes makes all store builds. With `-Poverdub.otherPlugin=released`, it is the plugin of the version that the build script of the compiler names. Gradle takes it from the Maven ZIP of the GitHub release and checks its checksum. The apps have to behave in the same way. A pull request runs a part of the tests with it. All that can run with it do so [on `main`](../.github/workflows/released-plugin.yml) after the merge. The others need the same plugin on both sides: the [build script](../modules/compiler/build.gradle.kts) leaves out the classes for hot reload, and single tests ask for `Compiler.hasOtherPlugin`. Start that workflow for your branch if you change what an update needs from the installed app: `gh workflow run released-plugin.yml --ref <branch>`. A test for something that only a new store build has goes into [`released-failures.txt`](../modules/compiler/src/test/resources/released-failures.txt) with the reason and a part of its message. It fails if it works by now or fails in another way. If users can run into it, the README has to name it under "Known limits". `FrozenAppTest` makes updates for stored apps (`src/test/frozen`). If it fails, the change breaks every app in the store: do without it or raise `Op.FORMAT`. Only then delete the apps and make them again with a version that is out, with `:overdub-compiler:test --tests '*FrozenAppTest*' -Poverdub.freeze=true`.
- **The package `parts`, `ModuleState.kt`, `Neighbors.kt` or `Link.kt`:** `:overdub-compiler:test --tests '*ModulesTest*' --tests '*BridgeClassesTest*' --tests '*NamesTest*' --tests '*ModuleFilesTest*' --tests '*ChangesTest*'`, and the programs of two modules: `conformanceTest -Poverdub.conformance=boxInline,sameFileInSource`.
- **Anything in `modules/runtime`:** its own tests, and on a Mac the ones of the Gradle plugin. After a change to the interpreter also the [benchmarks](benchmarks.md), before and after.
- **`Reports.kt`, `CrashTrace.kt` or anything else that the app sends:** also the tests of the server.
- **`ResourceFiles.kt`, or a new version of Compose:** `:overdub-gradle-plugin:test --tests '*ResourcesTest*'`, and the check by hand below.
- **`modules/dev`, `HotReload.kt`, `Refresh.kt`, `Dev.kt` or `DevServer.kt`:** `:overdub-compiler:test --tests '*HotReload*'`, `:overdub-cli:test :overdub-dev:jvmTest`, `:overdub-gradle-plugin:test --tests '*DevReleaseTest*'` (`overdub dev` with a running app and only kept releases), and on a Mac `:overdub-gradle-plugin:test --tests '*NativeAppTest*'`. Then try it in [`samples/counter`](../samples/counter) and look at the window: keep a counter above zero and check that it survives.

## Development UI

Rotate the mobile sample during a live preview and check that the selected server reconnects. Android may recreate the activity and reset the counter’s in-memory state. Check that the inset and separator share the progress tint and that content starts below or beside the bar. Repeat with dark mode. Let the app set the opposite status icons, at the start and again while it runs: on the bar they have to stay readable, and in landscape they have to be as the app wants. Do this on iOS and on Android before and after 15, which keep the color in different places. On desktop, move the window to each screen edge and maximize it. Point at the icon, open the controls and close them with Escape. The icon has to stay under the pointer, and the keyboard has to return to the app. Paste a link while the app stays usable. On Linux repeat it without a compositor. On Android TV, select a control in the app, press Menu, navigate with the D-pad and return with Back. Check that the original app control still responds. Check the same path while a build removes a focused action. In a TV player, consume Menu down and pass the release through. Verify that only the player responds. Use the player’s settings action in `DevTvMode.InApp`, enter picture-in-picture with `Hidden` and return to the same player. Check that Left and Right move between a server and its forget button. The JVM tests exercise these key events in a Compose scene.

Run `./gradlew :overdub-dev-ui:jvmTest :overdub-dev:jvmTest :overdub-cli:test`. `:overdub-dev-ui:jvmNucleusTest` opens real windows of Nucleus and checks the place of the bubble, its owner, the keyboard, minimising, quitting and what it draws. On a Mac the windows stay behind all others and never get the real keyboard. No permission is needed. Full screen is only tried in CI, because it would take the screen from you. Set `OVERDUB_BUBBLE_EVIDENCE` to an existing folder to keep the pictures. CI opens them on a Mac, on Windows, and on Linux with X11 and a window manager, inside of the jobs Native apps with Kotlin 2.4, Windows agent tools and Lint. On Windows and Linux only the place, the size, the keyboard and quitting are checked. The mobile frame keeps the app and reloader in the root composition. Verify this with a live text edit in both orientations. The connection and tap count should survive the edit. The desktop tests check that the rim stays intact ahead of the moving tile during Applying → Live. They sample both directions between Live and every pose with an upper-right gap to catch flashes inside the notch. They render the loading and applying marks, reconnecting ticks and the bar with a simulated top inset and a stream of packets. They check where the bubble goes on every side of the screen, and that its icon stays in place from the icon to the status and the controls. They also check that the landscape rail leaves room for an upright label and fills from the bottom through the left inset in a right-to-left layout. They check that the fill reaches the edge before fading on success, failure and cancellation. The host tests control the clock to check warm build predictions, failed builds and outliers. The protocol tests cover older clients, Gradle task milestones, build errors and packet boundaries. Compile the Android variant with `./gradlew -Poverdub.android=true :overdub-dev-ui:compileAndroidMain` and the Apple variants on a Mac.

In the [counter with controls](proposals/hot-reload.md#in-app-controls), tap before opening the sheet and again after closing it. Connect, save a text edit and check that the count survives. Pause on a snapshot, save again and resume. Break compilation, repair it and disconnect the server. Check that the mark splits and rejoins, the fill extends through the status inset, the connection retries and the last preview stays visible. Stop and reopen to verify there is no automatic connection.

## Startup and publishing

`UpdateCommandTest` builds an app with the generated shortcuts, changes the composable that confirms startup and publishes without a list of files. It starts the app in separate processes to check downloading before composition, a cancelled confirmation and a successful one. `UpdateTest` also checks that a failed or check-only run cannot leave files selected for signing. Run both with `./gradlew :overdub-cli:test :overdub-gradle-plugin:test --tests '*UpdateCommandTest*'`.

The closure classes for Kotlin/Native and JVM function references are checked in so every build, including DotKt, compiles the same source. Run `python3 scripts/generate-closures.py` and then `./gradlew :overdub-runtime:spotlessApply` to regenerate them. CI checks the result against Git. Run the full conformance suite for changes.

## Universal updates

Run `./gradlew :overdub-gradle-plugin:test --tests '*UniversalTest*' :overdub-cli:test :overdub-dev:jvmTest :overdub-runtime:jvmTest`. The fixture publishes before building the other app, compares the HTTP requests of the two installs, runs them again offline and checks tampering, withdrawal and incompatible builds. It also checks a single compilation across two release manifests, one conditional request per exact update, external inventory integrity and JVM dependency content. CheckInTest covers the rollout server path. The iroh test asks for an index and an individual piece.

For a live check, build two copies of the counter with the default settings, changing only the text in `greeting` between builds. Connect both to the same trusted dev key, tap the counter and edit the text again. Check that the count survives. Setting `server = null` should return to the original code.

## Add a kind of change

If an update was wrong without a word, or refused without a reason, add the change to the list in [`ChangesTest`](../modules/compiler/src/test/kotlin/at/quickme/overdub/compiler/ChangesTest.kt): the old code, the new code, and what shows it in Kotlin and in Java. The test then tries it at every place. If it cannot be an update there, add it to one of these lists of the place:

- `refused`: Overdub has to refuse it. The message has to name what changed, so a mistake in the code of the test does not count.
- `needless`: the same, but it would not be necessary. We accept that.
- `recompiled`: it changes the compiled code of a module without the plugin. Gradle notices that, not the compiler plugin.
- `limits`: the update is wrong. Only for what [ADR 0011](decisions/0011-modules-are-compiled-apart-and-linked-in-the-build.md) has under "Known limits".

The whole table takes many minutes on a busy computer. This tries only some changes, at every place:

```sh
OVERDUB_KINDS="constant, default value" ./gradlew :overdub-compiler:test --tests '*ChangesTest*'
```

## Add a program that is updated

The programs in [`updates`](../modules/compiler/src/test/updates) are for what happens while an update runs: threads, objects that start, memory. Each is two versions in one file. `<<old|new>>` is `old` in the installed app and `new` in the update, and `result()` has to return the same with the update as in a native build of the new version. Write `// REFUSED: <text>` in the first line if the update has to be refused with this text. Run those of any folder:

```sh
OVERDUB_UPDATES=/tmp/updates ./gradlew :overdub-compiler:test --tests '*UpdateProgramsTest*' --rerun
```

## Work with the conformance suite

Run only programs whose path contains one of these texts:

```sh
./gradlew :overdub-compiler:conformanceTest -Poverdub.conformance=bridges,suspend
```

Run your own programs from any folder. Each file needs a function `box()` that returns `"OK"`:

```sh
./gradlew :overdub-compiler:conformanceTest -Poverdub.conformance.programs=/tmp/programs
```

The result is in `modules/compiler/build/reports/conformance.txt`. It names every failure and counts what was skipped and why.

If a program fails that is not in [`known-failures.txt`](../modules/compiler/src/conformanceTest/known-failures.txt), Overdub does something wrong. Fix it. An entry there needs a reason that is not "I don't know".

If a real app shows a mistake, make the smallest program that shows it, put it into [`programs`](../modules/compiler/src/conformanceTest/programs) and see it fail before you fix it.

## Check your own app

`-Poverdub.mode=force` builds the app and an update that contains every function. Run the tests of your app with that update installed. They have to pass like without it.

## What no test covers

- **Phones.** The runtime tests run in the iOS Simulator. No automated test starts the app on a phone. See [what we tried by hand](#phones) and test your store build and an update on a real device before you ship it.
- **Images and fonts on Android and iOS.** `ResourcesTest` builds an Android app and an update and checks the store build. `ResourceFilesTest` uses a stand-in for Compose. `FontFilesTest` checks that Android has the font file before the UI starts and what happens on a full disk. For drawing on both platforms, see the [manual check below](#images-and-fonts).
- **Shrunk apps.** A test lets R8 build an Android app and fails on its warnings about our classes. It does not run the result: R8's output for the JVM crashes in this setup, with and without Overdub.
- **The download in `check/action.yml`.** CI runs the action on the sample, but with the command line tool from the source. Only a release has the file that it fetches.
- **A real UI as machine code.** The test on macOS uses the Compose runtime without a window. Layout, drawing and touch are only used in the sample.
- **Maven Central.** The tests look for the files and the metadata that it asks for. CI signs them with a key that it throws away, but only a stable release uploads them to Central.
- **Speed.** [`benchmarks`](benchmarks.md) measures it, but only when somebody runs it. No test fails if something gets slower.

### Phones

On 2026-12-24 we tried going back after a crash and a hang, then a repair, on an iPhone 15 (iOS 27.2) and a Pixel 11 Pro (Android 17, release build with R8). We also tried hot reload on the iPhone.

We also tried the [deployment server](../server/README.md) with release builds on both phones.

| When | Phone and commit | What we saw |
| --- | --- | --- |
| 2026-12-24 | Pixel 11 Pro, Android 17 with R8, `8650f02` | Check-ins, rollout by group, automatic pause, undo and a newer rollout. We also tried damaged updates, a server that went away and invalid replies. |
| 2026-12-25 | Pixel 11 Pro, with the runtime of `1c7da67` | The app died twice before `worked()`. The third start ran the shipped app and reported the failure. An Android job started the next update without a UI. It reported `worked` after the screen opened and survived four minutes in the background. |
| 2026-12-25 | iPhone 15, iOS 27.2.1, `10b6934` | The staff rollout, automatic pause, undo and a newer rollout worked. The app returned to its last working update after one uncaught exception, two hangs or two process deaths. A download woke the app, then we started it three more times without opening the UI. None counted as a failure. After 50 minutes in the background, the same process came back with its update. |
| 2026-12-31 | Pixel 11 Pro, Android 17 with R8, `57101b9` | Each of four starts of a new update by a broadcast counted as 1 at first and as 0 when the main thread was free. A start whose UI died after 1.5 seconds stayed counted, also after another start without a UI. `UpdateEffect` took it back after five seconds. Then three such starts in a row, and the next one ran the shipped app and reported `WENT_BACK`. Without the permission `INTERNET`, a check said so. |
| 2027-01-01 | Emulators, Android 9, 12 and 17 with R8, `69c9e99` | The app ended its process in the background. After a restart, `rememberSaveable`, a `listSaver` and a `SavedStateHandle` restored the text, list and new enum entries, including one with an interface. A second update kept them when the entries stayed the same. Adding an entry or withdrawing the update cleared the form once. The next restart restored what we had entered. On Android 9 we also rotated the screen twice in the same process and kept the new entries and the text. |
| 2027-01-01 | Emulators, Android 12 and 17 with R8, `7c4a785f` | On Android 17, a `ComposeView` in an AndroidX fragment crashed on the first update with a `ClassCastException` before the fix. On both emulators the fixed app kept the fragment and its string argument. The new entries, list and text survived process death and the next compatible update. Withdrawal reset those values once. |
| 2027-01-01 | Emulators, Android 9, 12 and 17 with R8, `d72cab72` | All 81 checks passed across three apps. On Android 9 a `ComposeView` in a fragment had crashed when a saved native entry reached the update. The fixed app kept the fragment argument, restored the new entries after process death and rotation, and kept the list and text across compatible updates. A withdrawal cleared the form once. With Fragment 1.8.9 and Robolectric on APIs 28, 31 and 36, a restored parent added no duplicate child. |

We tried hot reload over iroh on 2026-12-25 with `samples/counter` and debug builds:

| Where | What we saw |
| --- | --- |
| iPhone 15, iOS 27.2.1 | Seven changes in the same network, and one after `overdub dev` was away for three seconds: on the screen 35 to 130 ms after the update was ready. Three more with every direct way blocked, only through a relay: 110 to 200 ms, but ten seconds until the first connection. |
| Pixel 11 Pro, Android 17 | Eleven changes with adb over Wi-Fi. We disconnected adb for twelve seconds in the middle, and no change took longer because of that. |
| Android emulator without any network, only adb | 15 changes. We interrupted adb three times and stopped `overdub dev` once. The changes right after that took up to 1.5 seconds longer. The app kept its state. |
| iOS Simulator | Four changes, also after `overdub dev` was away. The app kept its state. |

If a phone is locked, Android takes the network away from the app. Hot reload goes on when the app is visible again.

On both phones the server saw signals with and without an update. Crash reports named the interpreted functions and left out the exception messages. One real failure and two simulated failures paused a rollout. New devices got no update. When the server accepted a connection and sent nothing, both apps reached `worked()` after five seconds and reported the timeout after 60 seconds.

### Images and fonts

We tried `f4dc3a9` on a Pixel 9 emulator (Android API 37.2) on 2026-12-24 and on an iPhone 18 Pro Max simulator (iOS 27.0), a Pixel 11 Pro and an iPhone 15 on 2026-12-25. Both Android builds used R8.

All four showed the changed files in light and dark themes on three starts, then the new image and font weight, and the shipped files again after undo. The physical iPhone disconnected before it fetched the undo, so we repeated the last update and the undo there with a new build of the same commit.

After a change to `ResourceFiles.kt`, repeat this on both platforms. Check each screen in light and dark themes.

1. Start a store build that shows a PNG with a dark variant, a vector image, text in two font weights and a file read with `Res.readBytes`.
2. Change only the files. Install the update and start the app three times. The unchanged code must show the new files each time. On Android, look for the two `<number>-<index>.font` files next to the update.
3. Publish another update that adds an image and a third font weight. Check that both appear.
4. Take the update back. On the next start after the download, check that the original screen is back, the extra font files are gone and the server sees the shipped build. Check the events in the log.

We still need to try another language or screen density and several weights in one font file.

## Android development APKs

`./gradlew :overdub-apk:test :overdub-apk-tools:test :overdub-cli:test :overdub-dev:jvmTest` covers the envelope, the difference between two APKs, compatibility, bounded downloads and iroh. In `server/`, run `./gradlew :backend:test -Pconsole=off` for signed uploads, segmented downloads, groups and adoption.

With the Android SDK, run `./gradlew -Poverdub.android=true :overdub-dev-shizuku:assembleRelease :overdub-gradle-plugin:test --tests '*ApkPluginTest*'`. The published plugin must add the updater only to debug. The Shizuku provider and permission require explicit opt-in. The [sample](../modules/apk-sample) can test two real APKs signed with the same debug keystore. Use a fresh test device and a new working directory under `build/`.

```sh
./gradlew :overdub-cli:installDist
cli=modules/cli/build/install/overdub/bin/overdub
mkdir -p build/apk-test
key=build/apk-test/publisher.key
public=$("$cli" keygen --one "$key" | tail -1 | tr -d '"')
./gradlew -Poverdub.android=true -PsampleKey="$public" -PsampleCode=2 :apk-sample:assembleDebug
"$cli" publish-apk modules/apk-sample/build/outputs/apk/debug/apk-sample-debug.apk \
    --key "$key" --to build/apk-test/public
adb reverse tcp:18872 tcp:18872
python3 -m http.server 18872 --bind 127.0.0.1 --directory build/apk-test/public &
pid=$!
./gradlew -Poverdub.android=true -PsampleKey="$public" :apk-sample:connectedDebugAndroidTest
kill "$pid"
adb reverse --remove tcp:18872
```

The test discovers the offer on an incompatible preview, checks the dialog, downloads and verifies the APK, defers installation while busy, remembers dismissal and retries explicitly. With unknown sources disabled it checks that the client requests approval. With `-PsampleMode=SHIZUKU` on a fresh device without Shizuku, it checks the actual provider registration and Android fallback. A test installer simulates the permission response while the app is paused. The test stops before changing the device’s installation policy.

For an interactive check, install build 1 again, use **Check for updates** and accept the upgrade. Reopen the app and confirm it shows 1.2. Repeat with `-PsampleMode=AUTOMATIC`. For Shizuku, use `-PsampleMode=SHIZUKU` when building both APKs and follow the [in-app authorization steps](android-apk.md#optional-shizuku-installer). Try with approval, with approval revoked, and after stopping Shizuku. Only the authorized development app should install via Shizuku. Verify that the device has no Overdub Installer app.

## Tracks in a release app

`:overdub-apk:test` covers what the app decides and the links, and `*ApkPluginTest*` the release build type and `overdub share`. `*DevReleaseTest*` covers `overdub share --live`. The release build of the [sample](../modules/apk-sample) has the rest: it counts its starts, so you see that the data stays. It needs a deployment server at `http://127.0.0.1:18873` with an app `sample`, its keys from `overdub track setup`, and `adb reverse tcp:18873 tcp:18873`.

```sh
./gradlew -Poverdub.android=true -PsampleCode=7 -PsampleKey=… -PsampleTrackKey=… \
    -PsampleServer=http://127.0.0.1:18873/sample -PsampleName=-camera :apk-sample:assembleRelease
```

Build Main and some branches with other names. One of them gets `-PsampleMigrations=0000000000000001,0000000000000002`, and one the name `-crash`, which crashes at the start. Sign Main with `apksigner` and publish it with `publish-apk`, and the branches with `overdub track publish`. Then check on a device:

1. Main, a new branch, an older one, and Main again. The number of starts goes on.
2. The branch with a migration warns before, and Main says afterwards that it does not know the data. **Delete everything** installs Main without the data.
3. The build that crashes is repaired by installing Main over it. Over the branch with a migration, Main refuses to start and opens the settings of Android, and the data is still there for that branch.
4. Cancel **Delete everything** at the question of Android, then install the same APK by hand: the data stays. Confirm it for a branch: the app begins at 1 and knows its track.
5. A track that has ended says so, and the app stays on it.

## Agent tools

Run `./gradlew :overdub-cli:installDist :overdub-cli:test :overdub-dev:jvmTest` and `python3 scripts/test-agent.py` with Java 21+, Python 3 and the Android SDK. The script builds a temporary counter under `build/agent-tests`. It starts the CLI, two counter JVMs, a form and a paired JVM process. It tries conflicting writers, retries, stale nodes, text entry and resource contention. Additional fixtures check the first composition at a selected revision, a top-level label that calls an edited helper, restoring the original color when returning to the base, a slow snapshot and a password beneath cleared semantics. The host must distinguish prior output from new builds. A deliberate compile error must reach host history. A start value that throws must be refused while the paired process keeps the revision before it. A process without pairing must report crashes in the history of the host, with the function but without the message. A valid save must change only the selected scene, and a process with paused frames must report installation before rendering. Set `OVERDUB_AGENT_EVIDENCE` to an existing folder to retain both PNGs.

For changes to the protocol, also run the [hot reload checks](#which-one-do-i-need). Try the [paired sample](agent-tools.md#try-the-counter) on Android and iOS. Tap before pairing and after disconnecting. Verify the count survives. Send the app Home, check status and events, change a label, return and compare the reported rendered revision to the UI. Verify revocation stops queries. Check a release APK built without the dev dependency contains neither the observer nor the scene runner.
