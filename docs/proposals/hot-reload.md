# Proposal: hot reload on every platform

Status: it works in this repository. It was tried with a small app on the desktop, on an Android phone (Pixel 11 Pro, Android 17) and on an iPhone (iPhone 15, iOS 27.2). A test also runs it as machine code on macOS. The decision is [ADR 0008](../decisions/0008-hot-reload-sends-updates.md).

In one sentence: save a file and see the change in the running app, with its state, on the phone as well as on the desktop.

## What others do

| | [Compose Hot Reload](https://github.com/JetBrains/compose-hot-reload) | [Compose HotSwan](https://github.com/skydoves/compose-hotswan) | [compose-ios-hot-reload](https://github.com/solufee/compose-ios-hot-reload) | Overdub |
| --- | --- | --- | --- | --- |
| Desktop | yes | yes | no | yes |
| Android | experiment | yes | no | yes, tried once |
| iOS Simulator | no | yes | experiment | yes, tried once |
| A real iPhone | no | no | no | yes |
| How | exchanges classes | exchanges classes; on iOS loads a small library | links new machine code into the app | installs an update |
| `remember` | stays on the desktop, is lost on Android | stays; limited on iOS | stays if only the body of a function changed | stays if the `remember` calls of a function stay the same |
| Several modules | yes | see there | yes | those with the plugin |

This is what the projects say about themselves in December 2026. We did not try them.

React Fast Refresh and Vite set the bar for how it should feel: a component keeps its state as long as its hooks stay the same. Overdub follows the same rule with `remember`.

**Is it worth having our own?** Not for the desktop, and not for Android alone: there are good tools for both. The reason is the **real iPhone**. It runs only machine code that was signed before, which is why the others stop at the Simulator. An interpreter needs no new machine code. The second reason is that every reload tests the way that real updates take.

## How it works

```
 editor            overdub dev                         running app
 save  ──────────▶ gradle --continuous -Poverdub.mode=dev
                   │ compiles, compares with the installed build
                   ▼
                   update.ovd ──▶ iroh, at the key of this checkout ◀── OverdubDev { App() } waits here
                                                                    │ installs the update
                                                                    ▼
                                                      Compose runs the changed functions again
```

1. A normal build of the app leaves its manifest in `build/overdub/installed`. The mode `dev` compares with that, not with a release.
2. `overdub dev` offers the newest update of every build. An app asks for its own build, again and again, and gets the next one as soon as it is there. It finds the computer by its public key, over [any way there is](../decisions/0013-hot-reload-over-iroh.md).
3. The update says for every composable which `remember` calls it has, in which order. If they are the same as before, Compose runs the function again with the values that it already keeps. If not, Compose throws away the group of this function only, and it starts anew. Popups, dialogs and the rows of a `LazyColumn` are compositions of their own. Overdub asks Compose for all that are alive, so they change in the same way.
4. If the update replaces a class, objects of the old one may be anywhere. Then the whole UI starts again. Overdub takes what `rememberSaveable` holds from the old UI and gives it to the new one, as Android does when the screen rotates. If the UI crashes with these values, it starts once more without them.
5. An error in the code appears in the terminal. The app keeps running with the last version that worked.
6. If the UI crashes with a change, at once or later on another screen, the version before it comes back, and the app says why in its log. A crash at once can also come from values that another version had saved with `rememberSaveable`, so Overdub tries the change a second time first. The next save is compared with the version on the screen. `overdub dev` names the functions of the update that crashed, without the message of the exception, because that can contain what somebody typed. A refused change is reported there with its reason.
7. If a top-level value throws while it starts, such as `val port = "x".toInt()`, the UI has not seen the change yet. The version before it goes on with all of its state, and the app reports the change as refused. Overdub does not try it a second time.

Gradle ends together with `overdub dev`. If something kills `overdub dev` so hard that it cannot do that, the next start in the same checkout ends that Gradle first and says so. `.gradle/overdub/gradle.pid` remembers which process it is. If there is any doubt that it is still the same one, it stays. The Gradle daemon and the builds of other checkouts are left alone.

Compose sometimes stores an argument to compare it on the next call. It skips this for a constant. Changing `Counter("a")` to `Counter(word())` or the other way around can move the values that `Counter` remembers. Hot reload then starts the calling function anew so that Compose reads each value from the right place.

## In-app controls

To try the optional frame, use the same environment in both terminals. From the repository root, build the CLI with `./gradlew :overdub-cli:installDist`. Then run the following in `samples/counter`.

```sh
export ORG_GRADLE_PROJECT_controls=true
./gradlew run
```

In the second terminal, set the same variable and start `../../modules/cli/build/install/overdub/bin/overdub dev --target desktop`.

For Android, the included build also needs `overdub.android=true` to supply the Android library variant. The published library already includes it. Run the two commands in separate terminals in `samples/counter`. Set these variables in both terminals so the app and the CLI build the same sources.

```sh
export ORG_GRADLE_PROJECT_controls=true
export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.project.overdub.android=true"
./gradlew :androidApp:assembleDebug
# Install and start the debug app, then in the other terminal run
../../modules/cli/build/install/overdub/bin/overdub dev --target android
```

If Gradle cannot restore `buildFusService` in the composite build, retry the APK build with `--no-configuration-cache`. Rebuild the app after changing the Overdub libraries themselves.

Tap the bar and choose the computer. Opening controls keeps the app composed. A snapshot holds one running edit until you resume, switch or leave. It is never written to disk. A disconnect keeps the current code visible. Amber shows an interruption or recovery. A broken mark in red means the build, connection setup or edit failed. If the code does not compile, the open controls show the first errors with file and line.

The frame accepts a raw checkout key, `overdub://dev/…` or a signed HTTPS live link. Forward links with `incomingLink` and clear them in `onLinkHandled`. The app always asks before connecting to a link. Compare the full raw key or the signed computer fingerprint with the terminal. The last five approved checkouts are saved locally. A computer is recognized while one of its signed checkouts remains. Desktop saves choices per checkout when a build computer is available and per build otherwise. Mobile apps use their own preferences. When Android recreates the activity, the app reconnects to the selected server. Recreation ends a snapshot and closes any pending review. A new process still starts disconnected, unless you pass `connectAtStart = true`. Then it connects once per process to the computer whose key the build contains, never to a link or another saved server. After a stop, or a save that replaces the frame itself, it stays disconnected until the next start.

### Development-only sources

The counter is a development sample. Even its plain mode uses `overdub-dev`. In an app you ship, keep the dependency and all imports of the controls in development sources. For a shared Kotlin Multiplatform entry point, select one implementation of `Root` in the module with the plugin.

```kotlin
// build.gradle.kts
val controls = providers.gradleProperty("controls").orNull == "true"
kotlin.sourceSets.commonMain {
    kotlin.srcDir(if (controls) "src/controls/kotlin" else "src/plain/kotlin")
    if (controls) dependencies {
        implementation("at.quickme.overdub:overdub-dev-ui:0.1.0-beta.11")
    }
}
```

Put the [frame wrapper](../../README.md#built-in-controls) in `src/controls/kotlin/Root.kt`. In `src/plain/kotlin/Root.kt`, use the same package and declare `@Composable fun Root() { App() }`. Call `Root()` from the platform entry points. Set `ORG_GRADLE_PROJECT_controls=true` for the development app and CLI only. Leave it unset for release builds.

For a separate Android app module, use `debugImplementation("at.quickme.overdub:overdub-dev-ui:0.1.0-beta.11")` instead, with those two files under `src/debug/kotlin` and `src/release/kotlin`. The app module must be able to access the generated `OverdubApp` and your UI. The Android Gradle plugin selects the sources for each build type.

### Placement and input

Put the frame outside your app’s own safe-area padding. The mobile bar draws behind the top inset in portrait and the left inset in landscape. It consumes only that edge for the app. A thin separator shares the tint of the progress fill. In landscape the logo sits above a short horizontal label. Progress rises from the bottom. Tap the rail to see the full status and details alongside the controls. In portrait that information stays in the bar.

The upper-right gap stays open when the logo moves between Live and an open pose such as Build failed or Reconnecting. The tile moves through the gap as if the rim continued across it. Only the opposite break heals after a failure. Applying starts with a closed ring, so its tile cuts the notch directly as it moves out.

On Compose Desktop (JVM), a small icon floats to the left of the app window and follows it. Its colour and shape show the state. Point at it and it widens to show the status. Click it and the controls open in the same bubble, next to the app instead of on top of it. Click the status or press Escape to close them. The bubble grows away from the app and the icon stays under the pointer. Without room on the left it moves to the right of the app, and for a maximized window inside its upper left corner. The separate window leaves the app’s layout alone, and takes the keyboard only while the controls are open.

#### Nucleus

The same bubble floats next to a `DecoratedWindow` of [Nucleus](https://github.com/NucleusFramework/Nucleus), which opens its windows without AWT. An app adds nothing for that. Put the frame around the content of the main window, and open further windows from inside of it. They share its session and its bubble.

```kotlin
nucleusApplication {
    DecoratedWindow(onCloseRequest = ::exitApplication) {
        OverdubDevFrame(OverdubApp) { App() }
    }
}
```

It was built with Nucleus 3.0.9. On native Wayland an app cannot place its windows, so the bar stays inside the app there. `NUCLEUS_TAO_LINUX_RENDERER=x11` gives it the bubble. If the app hides its window but keeps it, the bubble stays on the screen: Nucleus does not report that. [ADR 0022](../decisions/0022-windows-of-other-toolkits.md) has the reasons.

On Android TV the default `DevTvMode.Overlay` shows a compact status in the upper left. Menu opens the panel only if the app leaves both the press and release unhandled. Up and Down move between actions, Left and Right reach adjacent actions, and the centre button selects. Back goes up one level. Menu closes the panel. Confirmation pages initially focus the close button. The status itself stays out of normal D-pad navigation.

### TV players

A full-screen player may handle Menu before Compose receives it. Give the player its normal keys and put an Overdub action in its existing settings or transport controls. Use the same entry on remotes without Menu. The action opens a separate dialog that takes D-pad focus while it is visible. Back returns to the player. The panel includes the session status when the overlay is absent.

Hoist the full-screen and picture-in-picture flags to the window root. Keep a single frame around the player and library as playback changes. In development sources, pass the action into the regular settings menu.

```kotlin
import androidx.compose.runtime.Composable
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.ui.DevTvMode
import at.quickme.overdub.ui.LocalOpenOverdubControls
import at.quickme.overdub.ui.OverdubDevFrame

@Composable
fun Root(pip: Boolean, fullScreen: Boolean) {
    val mode = when {
        pip -> DevTvMode.Hidden
        fullScreen -> DevTvMode.InApp
        else -> DevTvMode.Overlay
    }
    OverdubDevFrame(OverdubApp, tvMode = mode) {
        TvRoot(openDevControls = LocalOpenOverdubControls.current)
    }
}
```

Have the shared `TvRoot` accept `openDevControls: (() -> Unit)?`. Show the menu item only when the callback is available. The release implementation calls `TvRoot(openDevControls = null)`. This keeps all Overdub UI imports in development sources.

`InApp` leaves the screen and Menu key to the player. `Hidden` also dismisses the panel and removes the entry in picture-in-picture. The preview keeps running. An incoming link waits for visible review.

The frame and standalone bar follow the system’s light or dark appearance. Pass `darkTheme = isDark` to follow an app-level setting. The browser has no Overdub JS or Wasm runtime.

### Progress

The background fills from the leading edge through the status bar. The server times each Gradle build with a monotonic clock. It predicts the next save from the median of the last five successful incremental builds in this session. It excludes the first build and failures. With no history it estimates eight seconds at startup and 2.5 seconds per save. Gradle’s `overdubMode` and `overdubUpdate` tasks mark preparation and packaging. An app connecting partway through a build receives the elapsed time too.

The fill estimates work between milestones. Downloads report bytes and, for universal updates, the number of missing pieces received. Linking and applying reserve the last part of the track. Every attempt fills to 100% before fading, including failed and cancelled attempts. Read the label for the outcome. Waiting for the next save stays still.

The logo and progress changes use Material 3’s expressive springs. The tile drops into the open ring as an edit loads. The ring closes around it as the app applies the change. A new status redirects the motion from its current position. Where the ring and tile overlap, the background shows through. The gap stays open when hot reload stops.

Only a lost connection has an indefinite animation. The default `DevWaitTrack.Ticks` draws short pulses along the bottom edge. Choose `Breath` for a slow change in background intensity or `Wave` for a continuous wave.

```kotlin
OverdubDevFrame(OverdubApp, waitTrack = DevWaitTrack.Breath) { App() }
```

The client adds `ui/2` and the last build token to its ordinary poll. The reply header carries the token, byte count, elapsed milliseconds and expected milliseconds. The token changes on a new build, task milestone, success or failure. A change wakes the poll even without an update. The header never has compiler text. For a failed build the client asks once with `errors/1` and gets the first 2,000 characters of the errors, with paths relative to the project. Only the first line of each error is sent, because the lines after it can come from another tool. `overdub share --live` keeps them on the computer, because others have that link. Older hosts answer nothing to this, and the controls then point to the terminal. A save that compiles has an outcome instead: before the app asks for the next update, it says with `result/1` what became of the last one. An older `overdub dev` ignores that and still says that every update is on the screen. An older app sends nothing, with the same result. Older hosts return the original unframed bytes. New hosts also send those bytes to clients without the UI.

## Try it

```sh
./gradlew :overdub-cli:installDist
cd samples/counter
./gradlew run                                                        # first terminal
../../modules/cli/build/install/overdub/bin/overdub dev                       # second terminal
```

Then change a text or a colour in `App.kt` and save.

On an Android phone:

```sh
./gradlew :androidApp:installDebug
../../modules/cli/build/install/overdub/bin/overdub dev --target android
```

On an iPhone:

```sh
./gradlew iosApp                                                      # packs build/iphone/Counter.app
../../modules/cli/build/install/overdub/bin/overdub dev --target iosArm64
```

The sample has no Xcode project, so you sign and install the app with `codesign` and `xcrun devicectl`. In an app with an Xcode project, Xcode does that. The first time, iOS asks whether the app may use the local network.

In the iOS Simulator:

```sh
./gradlew iosSimulatorApp
xcrun simctl install booted build/Counter.app
xcrun simctl launch booted at.quickme.overdub.counter
../../modules/cli/build/install/overdub/bin/overdub dev --target iosSimulatorArm64
```

## Measured

Fourteen changes in a row to `samples/counter` on an iPhone 15 over Wi-Fi, from saving the file to the new picture: **1.3 to 3.7 seconds, 1.7 in the middle**. The computer was an Apple M5 Pro that was very busy with other builds. With a less busy Mac mini it took 0.7 to 1.8 seconds, 1.2 in the middle, in another small app. The changes were a text, a colour, logic, a new button, sizes, a new function, and all of it back.

- 0.1 seconds until Gradle notices the change.
- 1.1 to 3.5 seconds until the compiler has written the update.
- 0.06 to 0.25 seconds to the phone and onto the screen.

Overdub has to see the whole module, so incremental compilation is off, and the time grows with the module. With 18,000 lines a change takes about 4.5 seconds on the desktop. [Benchmarks](../benchmarks.md) has more numbers and shows how to repeat them.

`overdub dev` says for every change how long the app took to show it, or why it did not. If the running app cannot show all of it, that is [there as well](#what-a-running-app-does-not-show).

## Native views on iOS

Tried on an iPhone 15 with a button and a view of our own inside of Compose, and a navigation bar and a tab bar around it. All of them are Liquid Glass and written in Kotlin. A change took 0.7 to 1.8 seconds, the first one after the start up to 3.

| Change | What happens |
| --- | --- |
| `update` of a `UIKitView`: texts, colours, another style of glass | The view shows it and stays. |
| `factory` of a `UIKitView` | The view is made again, with all of the function around it. |
| What a tap does | The next tap does the new thing. |
| Title and buttons of the bar, set by Compose in a `SideEffect` | The bar shows it. A button stays there after its code is gone, unless a `DisposableEffect` removes it. |
| Code that makes the frame, such as the `UINavigationController` | Nothing. It ran when the app started. `overdub dev` names the function, and you build and start the app again. |
| A method that iOS calls, such as `layoutSubviews` | iOS uses the new one when it calls it the next time. |
| A UIKit class that the installed app does not use yet | The update is refused, with the name of the function. Offer the class to updates: `overdub { api.add("platform.UIKit/UISwitch") }`, and once more with `Meta` at the end for functions of the class itself. |
| A new subclass of a UIKit class, a new delegate, or one more overridden method | The update is refused. iOS needs machine code for that, so make a normal build. |
| Swift and SwiftUI | Overdub does not see them. |

So keep the frame small, and let Compose set whatever may change: title, buttons, colours.

Two things about glass that have nothing to do with hot reload:

- Compose draws in front of native views and cuts a hole for them, so there is nothing but the empty window behind the glass. With `UIKitInteropProperties(placedAsOverlay = true)` the view is in front, and the glass shows what Compose draws. Compose then cannot draw anything over it.
- The classes for glass are there since iOS 26. An app that names them does not start on an older one.

## What a running app does not show

Some code has already done its work when an update comes. `overdub dev` then says so behind the time, once for each edit:

```
on the screen after 240 ms, except setup: build and start the app again
```

| Edit | What it says |
| --- | --- |
| `main`, and functions that only it calls | `except setup: build and start the app again` |
| A function that returns a `UIViewController`, the `init` block of an `object`, and functions that only these call | `if the app has already used Registry, build and start it again` |
| The start value of a top-level `by` property such as `var title by mutableStateOf("Shop")`, or of a `var` that is not a constant | `if the app has already used title, build and start it again` |
| A function behind a remembered value, in content that a `val` of a library module keeps, such as `val header: @Composable () -> Unit = { … }` | `what header remembered stays as it is` |
| A property or an `init` block of a `ViewModel`. Its functions change at once. | `existing objects of Model keep their values` |
| A function behind a remembered object that may hold state | `what App remembered stays as it is` |
| A constant route of a `NavHost` | `new routes in App, so NavHost shows its start page` |

The controls in the app show the same, and `overdub agent events` has it as `notes`. Overdub only says what it is sure about. It says nothing about a function that other code calls too, or that is called in a lambda or a loop, because that can run again. Nor does it name what something remembers if the same save makes a part of the UI start anew. So no note does not prove that everything is on the screen. What had changed before `overdub dev` started is not named either.

## Limits

- **A function starts anew** if you add, remove or reorder a `remember` in it, or go back from such a change.
- **It also starts anew** if you change what Compose remembers: the calculation of a `remember`, or a lambda such as a click handler or a `SideEffect`. A local value, function or class that is used there counts, too.
- **A composable function that returns a value**, such as `fun rememberTitle() = remember { "Shop" }`, can belong to the function that calls it. If you change such a value, only that value is made again. If you add or remove a `remember`, a key of one or a branch around one, or change state in it, the caller starts anew. Overdub has to see the function once as it is in the installed app, so start `overdub dev` before you edit it. Otherwise such an edit does not show or the version before comes back.
- **A function behind a remembered value or a lambda** changes only that value, and the state around it stays. That works for numbers, texts, enums, value classes, lists of them, types with `@Immutable`, `derivedStateOf`, rows of a list and drawings. These keep what they have until they start again:
  - `remember { mutableStateOf(title()) }` and every other object that may hold state. Mark a class without state, such as a theme, with `@Immutable`.
  - An effect such as `LaunchedEffect(Unit)`. If it still runs, it calls the new function.
  - The default of a `staticCompositionLocalOf`, and a native view whose `factory` calls the function.
  - A composable function in one module if only a class in a module above it changed, which it knows through an interface.
  - Content in a `val` of a library module that other modules can read, such as `val content: @Composable () -> Unit = { … }`.
- **A changed route** of the open page brings `NavHost` back to its start page, also if a function behind the route changed. Other edits keep the open pages.
- **It can also start anew** if you go back to exactly what the installed app has.
- **Changing how an argument is passed** can start the calling function anew. This includes switching between a constant and a computed value, passing on a parameter and using a default argument.
- **Top-level values.** In development, Overdub recomputes a top-level `val` when it calls a changed function and its initializer is safe to repeat. It refreshes dependencies first, including across source files and modules. Values with side effects can require a new process. If one of them throws, what the others did before stays done. If a value of the version before cannot start a second time, the installed app comes back.
- **Put what you edit into a function of its own**, such as `OverdubDev(…) { App() }`. A change to content that stands directly in `setContent { … }` shows after a restart of the app.
- **One `OverdubDev` per process.** Only its window shows every edit, with its popups and dialogs. In other windows of the app a function that reads no state can keep its old version, and they do not start again if a class changes.
- **The whole UI starts anew** if a class gets another supertype, an existing field gets another type, an enum gets another entry or a data class another property. From then on every save starts it again, even if you only edit a text, until you make a normal build. A new method or a new subclass of a sealed class does not do that.
- **A start of the whole UI keeps `rememberSaveable`, not `remember`.** Texts, numbers, booleans, lists and maps of them and what navigation saves go on. An enum or an object of a class of your app starts with its first value, because its class can be another one now. A function in which the edit changes what it remembers or saves also starts anew where it saves something inside a loop, an `if` or a block such as `Column { … }`. On Android the same goes for what a dialog, a popup or a sheet saves inside of itself. After a crash, everything starts with its first value.
- Only modules with the plugin, like every update. Changes in others need a normal build. A change in one module also compiles the modules that use it.
- A changed file in `files/` is read when the app asks for it the next time. If it keeps what it has read, start it again.
- After a change to libraries, start the app again.

## Android and iOS

There is nothing to set up for a cable, a Wi-Fi or another network. The first build makes a key in `.gradle/overdub/dev.key` and puts the public half into the app. After `git clean` or in another checkout there is another key. To follow that computer, explicitly trust and pass its `overdub://dev/…` link to `OverdubDev`, or build and install the app there. [Universal updates](../decisions/0015-universal-updates.md) let compatible builds ask the same host for an index and fetch just the pieces they need.

- **Android:** the debug build needs the permission `INTERNET`. Since Android 17 an app also has to ask for `ACCESS_LOCAL_NETWORK`. Without it hot reload works over the cable, a VPN or the internet, but not directly through your Wi-Fi. See the manifests of `androidApp` in the sample. This allows it without asking: `adb shell pm grant <your app> android.permission.ACCESS_LOCAL_NETWORK`.
- **Several devices:** `overdub dev` uses all that adb shows. With `ANDROID_SERIAL` it is only one, as for adb itself.
- **iPhone:** the debug build needs `NSLocalNetworkUsageDescription` in its `Info.plist`, see `src/iosMain/app` in the sample. Without internet it does not find the computer.
- **iOS Simulator:** it goes directly to the Mac.

## Security

`OverdubDev` runs any code that the server sends, without a signature. That is why it is in a module of its own, `overdub-dev`: add it to debug builds only.

The app only takes updates from the computer that built it, because nobody else has the private key in `.gradle/overdub/dev.key`. Do not share that file. All connections are encrypted. If there is no direct way, they go through the relays of iroh, which cannot read them. [ADR 0013](../decisions/0013-hot-reload-over-iroh.md) says what they see.

## Next steps

1. Make it faster for large apps: compare only the files that changed.
2. Show errors in the app as well, like Vite does, and a small sign that a change has arrived.
3. A button in the Gradle plugin (`./gradlew overdubDev`) that starts the app and `overdub dev` together.
