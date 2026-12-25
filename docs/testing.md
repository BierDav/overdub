# Tests

An update has to behave exactly like a new native version. These are the tests that check it, from small to large:

| Command | What it does | Time |
| --- | --- | --- |
| `./gradlew :overdub-compiler:test` | Builds small apps, updates them, and compares the result with a native build of the new version. Also apps of several modules, refused updates, images, fonts and files, hot reload with a real Compose runtime, and R8. `ChangesTest` is the largest part: it tries about 40 kinds of change in a module at every place that this module can have in an app, also next to Java code and modules without the plugin. The only right results are "the same as a new version" and "refused". | 2 to 3 min |
| `./gradlew :overdub-compiler:conformanceTest` | Runs the tests of the Kotlin compiler three times: without Overdub, as a store build, and completely interpreted ([ADR 0004](decisions/0004-kotlins-own-tests.md)). Programs of two modules are compiled as two, among them those for inline functions. | 3 min on a fast laptop |
| `./gradlew :overdub-runtime:allTests` | Loading, signatures, damaged files and going back to an older update, on the JVM and as machine code. The latter needs a Mac and includes the iOS Simulator. | under 1 min |
| `./gradlew :overdub-gradle-plugin:test` | A project of its own uses the published plugin: store build, `overdubRelease`, update, start with the update. The same with an app of four modules. Then updates that crash, hang and repair, published with `overdub` and downloaded from a web server, with a process for every start. An app with images, fonts and files draws them without a window, and the test compares the colours: with an update, with another one, and after going back. On a Mac all of it also as an executable, together with hot reload. The repository it uses is the one of a release, and has to have what Maven Central asks for. | 2 to 4 min |
| `cd server && ./gradlew :backend:test -Pconsole=off` | The [deployment server](../server/README.md) over HTTP: steps, limits, groups, signals, taking back, messages, rights and sign-in, and one rollout with the real command line and runtime. With `OVERDUB_TEST_DATABASE` also against PostgreSQL. | under 1 min |
| `server/try-image.sh <image>` | Starts the image of the server and looks at it from outside: health, console, sign-in, data after a new container, and its end. Needs Docker. CI does it on amd64 and on arm64. | seconds |
| `./gradlew :overdub-cli:test` | Every command, and the server of `overdub dev`. | seconds |
| `./gradlew :overdub-gradle-plugin:test --tests '*UpdateCommandTest*'` | A part of the tests of the plugin: `overdub update` for two releases and for an app of two modules, with good and refused updates and code that does not compile. | 1 to 2 min |

The times are from an Apple laptop with a warm Gradle daemon.

## Which one do I need?

- **Code generator, bridges, interpreter or opcodes:** `:overdub-compiler:test` **and** `conformanceTest`.
- **The package `parts`, `ModuleState.kt`, `Neighbors.kt` or `Link.kt`:** `:overdub-compiler:test --tests '*ModulesTest*' --tests '*NamesTest*' --tests '*ModuleFilesTest*' --tests '*ChangesTest*'`, and the programs of two modules: `conformanceTest -Poverdub.conformance=boxInline,sameFileInSource`.
- **Anything in `modules/runtime`:** its own tests, and on a Mac the ones of the Gradle plugin. After a change to the interpreter also the [benchmarks](benchmarks.md), before and after.
- **`Reports.kt`, `CrashTrace.kt` or anything else that the app sends:** also the tests of the server.
- **`ResourceFiles.kt`, or a new version of Compose:** `:overdub-gradle-plugin:test --tests '*ResourcesTest*'`, and the check by hand below.
- **`modules/dev` or `HotReload.kt`:** `:overdub-compiler:test --tests '*HotReload*'`. Then try it in [`samples/counter`](../samples/counter) and look at the window: keep a counter above zero and check that it survives.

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

- **Phones.** Nothing here starts an app on Android or iOS. The tests of the runtime run in the iOS Simulator, but not an app. By hand, on 2026-12-24: going back after a crash and after a hang, and then a repair, on an iPhone 15 (iOS 27.2) and on a Pixel 11 Pro (Android 17, shrunk with R8), and hot reload on the iPhone. On the same day with the [deployment server](../server/README.md), on the Pixel 11 Pro only: check-ins, a rollout by groups, signals, reports of crashes with the names of interpreted functions in a shrunk app, a rollout that paused by itself, taking one back and a newer one after that, damaged files, a server that is gone or says something else, and starts without a UI. Test the store build of an app and an update on a real device before you ship it.
- **Images and fonts on Android and iOS.** `ResourcesTest` builds an Android app and an update for it, and looks at the store build: it has to find what it needs in Compose for Android. `ResourceFilesTest` shows a font from a file, but with a small stand-in for Compose. Nothing draws an image there. After a change to `ResourceFiles.kt`, try this with a store build on both: change a PNG, a vector image and a font that native code shows, and a file that `Res.readBytes` reads. Install the update, switch to the dark theme and to another language, and go back to the installed app. Every step has to show the right image at once. On Android the font comes from a file next to the update (`<number>-0.font` in the folder of `Updates`), so also try a font with several weights. `FontFilesTest` checks that the file is there before the UI starts, and what happens on a full disk.
- **Shrunk apps.** A test lets R8 build an Android app and fails on its warnings about our classes. It does not run the result: R8's output for the JVM crashes in this setup, with and without Overdub.
- **The download in `check/action.yml`.** CI runs the action on the sample, but with the command line tool from the source. Only a release has the file that it fetches.
- **A real UI as machine code.** The test on macOS uses the Compose runtime without a window. Layout, drawing and touch are only used in the sample.
- **Maven Central.** The tests look for the files and the metadata that it asks for, but only a release signs and uploads them.
- **Speed.** [`benchmarks`](benchmarks.md) measures it, but only when somebody runs it. No test fails if something gets slower.
