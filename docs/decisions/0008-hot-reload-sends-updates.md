# ADR 0008: Hot reload sends updates to the running app

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-28: it can also compare with a kept release.
- **Changed** 2026-12-30. JVM development builds reuse the last comparison.

## Context

Compose Hot Reload from JetBrains exchanges classes in the running app, on the desktop and as an experiment on Android. Other tools load new machine code in the iOS Simulator. None of them works on a real iPhone, because it runs only machine code that was signed before. Overdub can already replace functions in a running app without any new machine code. [The proposal](../proposals/hot-reload.md) compares them.

## Decision

Hot reload is an update like any other, made and delivered faster:

- The mode `dev` compares the source with the **last normal build on this computer**. Without one, or with `--release`, it compares with a [kept release](0006-releases-are-kept-on-purpose.md), so an app that was built elsewhere needs no second build here. The app names its build with every question, so `overdub dev` can wait for the first one and compile only for that. The last build here goes first, because then nobody has to open the app before Gradle starts.
- `overdub dev` runs Gradle continuously and offers every new update to the running apps. They ask over iroh since [ADR 0013](0013-hot-reload-over-iroh.md), before that over HTTP.
- `OverdubDev { … }` from `overdub-dev` waits for updates in the app, installs them and lets Compose run the changed functions again. State stays where it can.

There is no second mechanism. Whatever hot reload shows is what users will get, and every bug that it finds is one less in updates.

## Consequences

- It needs no special JVM, no debugger and no new machine code, so it works on real iPhones. It was tried on the desktop, on an Android phone, and on an iPhone 15 with iOS 27.
- On the desktop and on Android other tools are more mature: they know several modules and belong to the IDE. Whoever builds only for those should use them.
- On the JVM, Kotlin builds development classes incrementally. When Kotlin compiles all the sources, the plugin prepares the comparison in that same pass. Gradle takes the result only from the current build, after the classes have compiled successfully and the source hashes still match. For a partial pass, a separate Gradle task compares the edited files, their source dependencies and the generated templates. It keeps an unlinked part and an index under `build/overdub/incremental`. It replaces entries and reload groups in full-build order. The app can link changed parts without compiling Kotlin.
- A body edit can change an inferred type. The source outline includes the resolved return types of functions and properties, with type arguments and nullability. If one changes, the comparison includes the whole module so callers in other files can select a different overload.
- A missing or damaged index, a new base, changes outside ordinary function bodies or changes that affect initial values or exports can require a full comparison. Gradle logs the choice with `--info`. Set `overdub.incremental=false` in `gradle.properties` to use the original full build. For local JVM targets the CLI enables incremental compilation of common sources only when incremental updates are enabled and the Kotlin property is unset.
- Kotlin 2.5 can report mismatched actual declarations or an internal compiler failure after a common source edit. For these diagnostics in a failed local JVM build, the CLI restarts Gradle once with a changed input on the failed Kotlin task. Gradle recompiles that module in full, using its configured build directory. The input stays fixed on later saves. If the retry also fails, the preview waits for another edit.
- A local preview with JVM class files opens its port immediately. A Kotlin/Native output directory alone keeps the existing native startup sequence. It answers polls during the first build without offering any old update. It announces readiness and serves the app only after Gradle reports success. A failed first build keeps watching for a repair, which may reuse the previous update without rewriting it. Kept releases, shared links and agent sessions retain their own startup sequence.
- Android and native targets, store builds and shipping updates still compile whole modules.
- `overdub-dev` runs any code that the server sends, without a signature. It must never be part of a store build.
- The status was *proposed* until 2026-12-24, when it was tried on an iPhone, the main reason to have it.
