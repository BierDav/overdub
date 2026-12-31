# ADR 0008: Hot reload sends updates to the running app

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-28: it can also compare with a kept release.
- **Changed** 2026-12-30. JVM development builds reuse the last comparison.
- **Changed** 2026-12-31. A single remembered value or lambda is made again when a function behind it changes.
- **Changed** 2026-12-31. The app says what became of an update.

## Context

Compose Hot Reload from JetBrains exchanges classes in the running app, on the desktop and as an experiment on Android. Other tools load new machine code in the iOS Simulator. None of them works on a real iPhone, because it runs only machine code that was signed before. Overdub can already replace functions in a running app without any new machine code. [The proposal](../proposals/hot-reload.md) compares them.

## Decision

Hot reload is an update like any other, made and delivered faster:

- The mode `dev` compares the source with the **last normal build on this computer**. Without one, or with `--release`, it compares with a [kept release](0006-releases-are-kept-on-purpose.md), so an app that was built elsewhere needs no second build here. The app names its build with every question, so `overdub dev` can wait for the first one and compile only for that. The last build here goes first, because then nobody has to open the app before Gradle starts.
- `overdub dev` runs Gradle continuously and offers every new update to the running apps. They ask over iroh since [ADR 0013](0013-hot-reload-over-iroh.md), before that over HTTP.
- `OverdubDev { … }` from `overdub-dev` waits for updates in the app, installs them and lets Compose run the changed functions again. State stays where it can.

When a function changes, Compose still has what it made with the old one: a remembered value, the lambda of a list or a drawing, an argument that it takes for constant. Hot reload makes just that again:

- It follows the calls from the changed function to the composable functions that keep something of it. Those come into the update as well, also unchanged. The condition of a `remember` in them gets one more flag, and the runtime sets it once while it shows the update.
- A composable function that returns a value, such as `fun rememberTheme() = remember { Theme() }`, can have no group of its own. What it keeps then belongs to the functions that call it. They come into the update with it, because only they can run again. An edit in such a function makes its values again, too. If an edit changes how many values it keeps, their keys, the branches around them or its state, its callers start anew: Compose keeps all of it in one row, and the state behind would move to another place.
- It never starts a function anew for that. State below it, such as a counter on a screen under a remembered theme, is worth more than a fresh value.
- It only makes again what cannot hold state: numbers, texts, enums, value classes, lists, sets and maps of them, types with `@Immutable`, `derivedStateOf` and lambdas. In doubt the old value stays.
- It never refuses an update for that. A function that cannot be translated keeps its old value. So does content in a `val` that cannot get another value, because the start of its file or another module has read it already.
- What was made again once stays in every update until the next normal build, listed in `build/overdub/refreshed`. Otherwise undoing an edit would bring back the installed function, which cannot refresh anything, and the state would be lost.

Updates for users do not contain any of this: they take over at a start, when nothing is remembered.

There is no second mechanism. Whatever hot reload shows is what users will get, and every bug that it finds is one less in updates.

## Consequences

- It needs no special JVM, no debugger and no new machine code, so it works on real iPhones. It was tried on the desktop, on an Android phone, and on an iPhone 15 with iOS 27.
- On the desktop and on Android other tools are more mature: they know several modules and belong to the IDE. Whoever builds only for those should use them.
- On the JVM, Kotlin builds development classes incrementally. When Kotlin compiles all the sources, the plugin prepares the comparison in that same pass. Gradle takes the result only from the current build, after the classes have compiled successfully and the source hashes still match. For a partial pass, a separate Gradle task compares the edited files, their source dependencies and the generated templates. It keeps an unlinked part and an index under `build/overdub/incremental`. It replaces entries and reload groups in full-build order. The app can link changed parts without compiling Kotlin.
- A body edit can change an inferred type. The source outline includes the resolved return types of functions and properties, with type arguments and nullability. If one changes, the comparison includes the whole module so callers in other files can select a different overload.
- A missing or damaged index, a new base, changes outside ordinary function bodies or changes that affect initial values or exports can require a full comparison. Gradle logs the choice with `--info`. Set `overdub.incremental=false` in `gradle.properties` to use the original full build. For local JVM targets the CLI enables incremental compilation of common sources only when incremental updates are enabled and the Kotlin property is unset.
- Kotlin 2.5 can report mismatched actual declarations or an internal compiler failure after a common source edit. For these diagnostics in a failed local JVM build, the CLI restarts Gradle once with a changed input on the failed Kotlin task. Gradle recompiles that module in full, using its configured build directory. The input stays fixed on later saves. If the retry also fails, the preview waits for another edit.
- A local preview with JVM class files opens its port immediately. A Kotlin/Native output directory alone keeps the existing native startup sequence. It answers polls during the first build without offering any old update. It announces readiness and serves the app only after Gradle reports success. A failed first build keeps watching for a repair, which may reuse the previous update without rewriting it. Kept releases, shared links and agent sessions retain their own startup sequence.
- The first edit of a function behind a remembered value compares the whole module once, because the value can be in any file. If the value is inside of content without captured variables, which Compose moves into an object, every later save does that, as for a direct edit there.
- The app says what became of each update: shown, refused or crashed, with the reason. That is a question of its own on the same connection, because older versions of `overdub dev` read the question for updates by its lines and would ask in a loop if it had one more.
- The compiler also writes what the running app cannot show into its report, from the same graph of calls. It never comes into the update, because it depends on what an app has already run. `overdub dev` compares it with the last update that was shown and answers the app with what is new. It names only what is certain: a warning that is wrong once is not read the next time.
- Android and native targets, store builds and shipping updates still compile whole modules.
- `overdub-dev` runs any code that the server sends, without a signature. It must never be part of a store build.
- The status was *proposed* until 2026-12-24, when it was tried on an iPhone, the main reason to have it.
