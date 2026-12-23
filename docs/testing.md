# Tests

An update has to behave exactly like a new native version. These are the tests that check it, from small to large:

| Command | What it does | Time |
| --- | --- | --- |
| `./gradlew :overdub-compiler:test` | Builds small apps, updates them, and compares the result with a native build of the new version. Also refused updates, hot reload with a real Compose runtime, and R8. | about 1 min |
| `./gradlew :overdub-compiler:conformanceTest` | Runs the tests of the Kotlin compiler three times: without Overdub, as a store build, and completely interpreted ([ADR 0004](decisions/0004-kotlins-own-tests.md)). | 3 min on a fast laptop |
| `./gradlew :overdub-runtime:allTests` | Loading, signatures and damaged files, on the JVM and as machine code. The latter needs a Mac. | under 1 min |
| `./gradlew :overdub-gradle-plugin:test` | A project of its own uses the published plugin: store build, `overdubRelease`, update, start with the update. On a Mac also as an executable, with an update at the start and hot reload while it runs. | 2 to 4 min |
| `./gradlew :overdub-cli:test` | Every command, and the server of `overdub dev`. | seconds |

The times are from an Apple laptop with a warm Gradle daemon.

## Which one do I need?

- **Code generator, bridges, interpreter or opcodes:** `:overdub-compiler:test` **and** `conformanceTest`.
- **Anything in `overdub-runtime`:** its own tests, and on a Mac the ones of the Gradle plugin.
- **`overdub-dev` or `HotReload.kt`:** `:overdub-compiler:test --tests '*HotReloadTest*'`. Then try it in [`samples/counter`](../samples/counter) and look at the window: keep a counter above zero and check that it survives.

## Work with the conformance suite

Run only programs whose path contains one of these texts:

```sh
./gradlew :overdub-compiler:conformanceTest -Poverdub.conformance=bridges,suspend
```

Run your own programs from any folder. Each file needs a function `box()` that returns `"OK"`:

```sh
./gradlew :overdub-compiler:conformanceTest -Poverdub.conformance.programs=/tmp/programs
```

The result is in `overdub-compiler/build/reports/conformance.txt`. It names every failure and counts what was skipped and why.

If a program fails that is not in [`known-failures.txt`](../overdub-compiler/src/conformanceTest/known-failures.txt), Overdub does something wrong. Fix it. An entry there needs a reason that is not "I don't know".

If a real app shows a mistake, make the smallest program that shows it, put it into [`programs`](../overdub-compiler/src/conformanceTest/programs) and see it fail before you fix it.

## Check your own app

`-Poverdub.mode=force` builds the app and an update that contains every function. Run the tests of your app with that update installed. They have to pass like without it.

## What no test covers

- **Phones.** Nothing here starts an app on Android or iOS. Test the store build of an app and an update on a real device before you ship it.
- **Shrunk apps.** A test lets R8 build an Android app and fails on its warnings about our classes. It does not run the result: R8's output for the JVM crashes in this setup, with and without Overdub.
- **A real UI as machine code.** The test on macOS uses the Compose runtime without a window. Layout, drawing and touch are only used in the sample.
- **Speed.** Nothing measures how much slower the interpreter is, or whether that changed.
