# Proposal: hot reload on every platform

Status: a prototype works in this repository. It was tried with an app on the desktop and once on a phone (Pixel 11 Pro, Android 17). A test also runs it as machine code on macOS, which is what iOS uses. Not yet tried on iOS itself. The decision is [ADR 0008](../decisions/0008-hot-reload-sends-updates.md).

In one sentence: save a file and see the change in the running app, with its state, on the phone as well as on the desktop.

## What others do

| | [Compose Hot Reload](https://github.com/JetBrains/compose-hot-reload) | [Compose HotSwan](https://github.com/skydoves/compose-hotswan) | [compose-ios-hot-reload](https://github.com/solufee/compose-ios-hot-reload) | Overdub |
| --- | --- | --- | --- | --- |
| Desktop | yes | yes | no | yes |
| Android | experiment | yes | no | yes, tried once |
| iOS Simulator | no | yes | experiment | not tried |
| A real iPhone | no | no | no | not tried, nothing speaks against it |
| How | exchanges classes | exchanges classes; on iOS loads a small library | links new machine code into the app | installs an update |
| `remember` | stays on the desktop, is lost on Android | stays; limited on iOS | stays if only the body of a function changed | stays if the `remember` calls of a function stay the same |
| Several modules | yes | see there | yes | no |

This is what the projects say about themselves in December 2026. We did not try them.

React Fast Refresh and Vite set the bar for how it should feel: a component keeps its state as long as its hooks stay the same. Overdub follows the same rule with `remember`.

**Is it worth having our own?** Not for the desktop, and not for Android alone: there are good tools for both. The reason is the **real iPhone**. It runs only machine code that was signed before, which is why the others stop at the Simulator. An interpreter needs no new machine code. The second reason is that every reload tests the way that real updates take.

## How it works

```
 editor            overdub dev                         running app
 save  ──────────▶ gradle --continuous -Poverdub.mode=dev
                   │ compiles, compares with the installed build
                   ▼
                   update.ovd ──▶ http://127.0.0.1:4280/<build> ◀── OverdubDev { App() } waits here
                                                                    │ installs the update
                                                                    ▼
                                                      Compose runs the changed functions again
```

1. A normal build of the app leaves its manifest in `build/overdub/installed`. The mode `dev` compares with that, not with a release.
2. `overdub dev` offers the newest update of every build. An app asks for its own build and waits for up to half a minute until there is something new.
3. The update says for every composable which `remember` calls it has, in which order. If they are the same as before, Compose runs the function again with the values that it already keeps. If not, Compose throws away the group of this function only, and it starts anew.
4. If the update replaces a class, objects of the old one may be anywhere. Then the whole UI starts again.
5. An error in the code appears in the terminal. The app keeps running with the last version that worked.

## Try it

```sh
./gradlew :overdub-cli:installDist
cd samples/counter
./gradlew run                                                        # first terminal
../../overdub-cli/build/install/overdub/bin/overdub dev               # second terminal
```

Then change a text or a colour in `App.kt` and save.

On an Android phone:

```sh
./gradlew :androidApp:installDebug
adb reverse tcp:4280 tcp:4280            # the phone finds this computer
../../overdub-cli/build/install/overdub/bin/overdub dev --target android
```

In the iOS Simulator (this builds, but nobody has started it yet):

```sh
./gradlew iosSimulatorApp
xcrun simctl install booted build/Counter.app
xcrun simctl launch booted at.quickme.overdub.counter
../../overdub-cli/build/install/overdub/bin/overdub dev --target iosSimulatorArm64
```

## Measured

With `samples/counter` on an Apple laptop that was busy with other builds, from saving the file to the new frame:

- usually **0.8 to 2.5 seconds**
- once 8 seconds, because the first build in the mode `dev` was still running
- once 17 seconds, right after a compile error. The reason is not known yet.

Almost all of that is Gradle and the Kotlin compiler. Overdub has to see the whole module, so incremental compilation is off, and the time grows with the module. A large app will wait clearly longer; that has not been measured.

On the phone only one change was tried, the colour of the button. It appeared, and the counter kept its value. The time was not measured.

## Limits

- **A function starts anew** if you add, remove or reorder a `remember` in it, or go back from such a change.
- **Rows of lazy lists** and everything else with a composition of its own start anew, too.
- **The whole UI starts anew** if a class gets another supertype or an existing field gets another type.
- One Gradle module, like every update. Changes in other modules need a normal build.
- New images and fonts need a normal build. Texts work.
- After a change to libraries, start the app again.

## Android and iOS

- **Android:** `adb reverse tcp:4280 tcp:4280` leads the phone to your computer. The debug build has to allow plain HTTP, see `androidApp/src/debug` in the sample.
- **iOS Simulator, not tried:** it shares the network of the Mac. The app may need `NSAllowsLocalNetworking` in its `Info.plist`.
- **A phone over Wi-Fi, not tried:** `overdub dev --lan`, and pass the address of your computer as `server`. Everyone in the network can then read your updates.

## Security

`OverdubDev` runs any code that the server sends, without a signature. That is why it is in a module of its own, `overdub-dev`: add it to debug builds only. The server listens on `127.0.0.1` only, unless you pass `--lan`.

## Next steps

1. Try it in the iOS Simulator and on an iPhone, and correct what is wrong there.
2. Measure a large app. If the compiler takes too long, keep it running and compare only the files that changed.
3. Show errors in the app as well, like Vite does, and a small sign that a change has arrived.
4. Keep the state of lazy lists.
5. A button in the Gradle plugin (`./gradlew overdubDev`) that starts the app and `overdub dev` together.
