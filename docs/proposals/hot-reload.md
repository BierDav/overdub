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
3. The update says for every composable which `remember` calls it has, in which order. If they are the same as before, Compose runs the function again with the values that it already keeps. If not, Compose throws away the group of this function only, and it starts anew.
4. If the update replaces a class, objects of the old one may be anywhere. Then the whole UI starts again.
5. An error in the code appears in the terminal. The app keeps running with the last version that worked.
6. If the UI crashes with a change, at once or later on another screen, the version before it comes back, and the app says why in its log. A crash at once can also come from values that another version had saved with `rememberSaveable`, so Overdub tries the change a second time first. The next save is compared with the version on the screen. `overdub dev` does not know about the crash yet and says that the change is on the screen.

Compose sometimes stores an argument to compare it on the next call. It skips this for a constant. Changing `Counter("a")` to `Counter(word())` or the other way around can move the values that `Counter` remembers. Hot reload then starts the calling function anew so that Compose reads each value from the right place.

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

`overdub dev` says for every change how long the app took to show it.

## Native views on iOS

Tried on an iPhone 15 with a button and a view of our own inside of Compose, and a navigation bar and a tab bar around it. All of them are Liquid Glass and written in Kotlin. A change took 0.7 to 1.8 seconds, the first one after the start up to 3.

| Change | What happens |
| --- | --- |
| `update` of a `UIKitView`: texts, colours, another style of glass | The view shows it and stays. |
| `factory` of a `UIKitView` | The view is made again, with all of the function around it. |
| What a tap does | The next tap does the new thing. |
| Title and buttons of the bar, set by Compose in a `SideEffect` | The bar shows it. A button stays there after its code is gone, unless a `DisposableEffect` removes it. |
| Code that makes the frame, such as the `UINavigationController` | Nothing. It ran when the app started, and `overdub dev` still says that the change is on the screen. |
| A method that iOS calls, such as `layoutSubviews` | iOS uses the new one when it calls it the next time. |
| A UIKit class that the installed app does not use yet | The update is refused, with the name of the function. Offer the class to updates: `overdub { api.add("platform.UIKit/UISwitch") }`, and once more with `Meta` at the end for functions of the class itself. |
| A new subclass of a UIKit class, a new delegate, or one more overridden method | The update is refused. iOS needs machine code for that, so make a normal build. |
| Swift and SwiftUI | Overdub does not see them. |

So keep the frame small, and let Compose set whatever may change: title, buttons, colours.

Two things about glass that have nothing to do with hot reload:

- Compose draws in front of native views and cuts a hole for them, so there is nothing but the empty window behind the glass. With `UIKitInteropProperties(placedAsOverlay = true)` the view is in front, and the glass shows what Compose draws. Compose then cannot draw anything over it.
- The classes for glass are there since iOS 26. An app that names them does not start on an older one.

## Limits

- **A function starts anew** if you add, remove or reorder a `remember` in it, or go back from such a change.
- **It also starts anew** if you change what Compose remembers: the calculation of a `remember`, or a lambda such as a click handler or a `SideEffect`. A local value, function or class that is used there counts, too.
- **It can also start anew** if you go back to exactly what the installed app has.
- **Changing how an argument is passed** can start the calling function anew. This includes switching between a constant and a computed value, passing on a parameter and using a default argument.
- **Top-level values.** In development, Overdub recomputes a top-level `val` when it calls a changed function and its initializer is safe to repeat. It refreshes dependencies first, including across source files and modules. Values with side effects can require a new process.
- **Put what you edit into a function of its own**, such as `OverdubDev(…) { App() }`. A change to content that stands directly in `setContent { … }` shows after a restart of the app.
- **Rows of lazy lists** and everything else with a composition of its own start anew, too.
- **The whole UI starts anew** if a class gets another supertype or an existing field gets another type.
- Only modules with the plugin, like every update. Changes in others need a normal build. A change in one module also compiles the modules that use it.
- A changed file in `files/` is read when the app asks for it the next time. If it keeps what it has read, start it again.
- After a change to libraries, start the app again.

## Android and iOS

There is nothing to set up for a cable, a Wi-Fi or another network. The first build makes a key in `.gradle/overdub/dev.key` and puts the public half into the app. After `git clean` or in another checkout there is another key. To follow that computer, explicitly trust and pass its `overdub://dev/…` link to `OverdubDev`, or build and install the app there. [Universal updates](../decisions/0015-universal-updates.md) let compatible builds ask the same host for an index and fetch just the pieces they need.

- **Android:** the debug build needs the permission `INTERNET`. Since Android 17 an app also has to ask for `ACCESS_LOCAL_NETWORK`. Without it hot reload works over the cable, a VPN or the internet, but not directly through your Wi-Fi. See `androidApp/src/debug` in the sample. This allows it without asking: `adb shell pm grant <your app> android.permission.ACCESS_LOCAL_NETWORK`.
- **Several devices:** `overdub dev` uses all that adb shows. With `ANDROID_SERIAL` it is only one, as for adb itself.
- **iPhone:** the debug build needs `NSLocalNetworkUsageDescription` in its `Info.plist`, see `src/iosMain/app` in the sample. Without internet it does not find the computer.
- **iOS Simulator:** it goes directly to the Mac.

## Security

`OverdubDev` runs any code that the server sends, without a signature. That is why it is in a module of its own, `overdub-dev`: add it to debug builds only.

The app only takes updates from the computer that built it, because nobody else has the private key in `.gradle/overdub/dev.key`. Do not share that file. All connections are encrypted. If there is no direct way, they go through the relays of iroh, which cannot read them. [ADR 0013](../decisions/0013-hot-reload-over-iroh.md) says what they see.

## Next steps

1. Make it faster for large apps: compare only the files that changed.
2. Show errors in the app as well, like Vite does, and a small sign that a change has arrived.
3. Keep the state of lazy lists.
4. A button in the Gradle plugin (`./gradlew overdubDev`) that starts the app and `overdub dev` together.
