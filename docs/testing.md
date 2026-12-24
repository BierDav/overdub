# Tests

An update has to behave exactly like a new native version. These are the tests that check it, from small to large:

| Command | What it does | Time |
| --- | --- | --- |
| `./gradlew :overdub-compiler:test` | Builds small apps, updates them, and compares the result with a native build of the new version. Also apps of several modules, refused updates, hot reload with a real Compose runtime, and R8. | about 1 min |
| `./gradlew :overdub-compiler:conformanceTest` | Runs the tests of the Kotlin compiler three times: without Overdub, as a store build, and completely interpreted ([ADR 0004](decisions/0004-kotlins-own-tests.md)). Programs of two modules are compiled as two, among them those for inline functions. | 3 min on a fast laptop |
| `./gradlew :overdub-runtime:allTests` | Loading, signatures, damaged files and going back to an older update, on the JVM and as machine code. The latter needs a Mac and includes the iOS Simulator. | under 1 min |
| `./gradlew :overdub-gradle-plugin:test` | A project of its own uses the published plugin: store build, `overdubRelease`, update, start with the update. The same with an app of four modules. Then updates that crash, hang and repair, published with `overdub` and downloaded from a web server, with a process for every start. On a Mac all of it also as an executable, together with hot reload. The repository it uses is the one of a release, and has to have what Maven Central asks for. | 2 to 4 min |
| `cd server && ./gradlew :backend:test -Pconsole=off` | The [deployment server](../server/README.md) over HTTP: steps, limits, groups, signals, taking back, messages, rights and sign-in, and one rollout with the real command line and runtime. With `OVERDUB_TEST_DATABASE` also against PostgreSQL. | under 1 min |
| `server/try-image.sh <image>` | Starts the image of the server and looks at it from outside: health, console, sign-in, data after a new container, and its end. Needs Docker. | seconds |
| `./gradlew :overdub-cli:test` | Every command, and the server of `overdub dev`. | seconds |
| `./gradlew :overdub-gradle-plugin:test --tests '*UpdateCommandTest*'` | A part of the tests of the plugin: `overdub update` for two releases and for an app of two modules, with good and refused updates and code that does not compile. | 1 to 2 min |

The times are from an Apple laptop with a warm Gradle daemon.

## Which one do I need?

- **Code generator, bridges, interpreter or opcodes:** `:overdub-compiler:test` **and** `conformanceTest`.
- **The package `parts`, `Neighbors.kt` or `Link.kt`:** `:overdub-compiler:test --tests '*ModulesTest*' --tests '*NamesTest*'`, and the programs of two modules: `conformanceTest -Poverdub.conformance=boxInline,sameFileInSource`.
- **Anything in `modules/runtime`:** its own tests, and on a Mac the ones of the Gradle plugin. After a change to the interpreter also the [benchmarks](benchmarks.md), before and after.
- **`Reports.kt`, `CrashTrace.kt` or anything else that the app sends:** also the tests of the server.
- **`modules/dev` or `HotReload.kt`:** `:overdub-compiler:test --tests '*HotReloadTest*'`. Then try it in [`samples/counter`](../samples/counter) and look at the window: keep a counter above zero and check that it survives.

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
- **Shrunk apps.** A test lets R8 build an Android app and fails on its warnings about our classes. It does not run the result: R8's output for the JVM crashes in this setup, with and without Overdub.
- **The download in `check/action.yml`.** CI runs the action on the sample, but with the command line tool from the source. Only a release has the file that it fetches.
- **A real UI as machine code.** The test on macOS uses the Compose runtime without a window. Layout, drawing and touch are only used in the sample.
- **Maven Central.** The tests look for the files and the metadata that it asks for, but only a release signs and uploads them.
- **Speed.** [`benchmarks`](benchmarks.md) measures it, but only when somebody runs it. No test fails if something gets slower.
