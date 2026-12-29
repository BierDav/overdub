# ADR 0008: Hot reload sends updates to the running app

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-28: it can also compare with a kept release.

## Context

Compose Hot Reload from JetBrains exchanges classes in the running app, on the desktop and as an experiment on Android. Other tools load new machine code in the iOS Simulator. None of them works on a real iPhone, because it runs only machine code that was signed before. Overdub can already replace functions in a running app without any new machine code. [The proposal](../proposals/hot-reload.md) compares them.

## Decision

Hot reload is an update like any other, made and delivered faster:

- The mode `dev` compares the source with the **last normal build on this computer** instead of a release.
- `overdub dev` runs Gradle continuously and offers every new update to the running apps. They ask over iroh since [ADR 0013](0013-hot-reload-over-iroh.md), before that over HTTP.
- `OverdubDev { … }` from `overdub-dev` waits for updates in the app, installs them and lets Compose run the changed functions again. State stays where it can.

- An app that was built elsewhere needs no second build here. Without a last build, or with `--release`, the source is compared with a [kept release](0006-releases-are-kept-on-purpose.md). The app names its build with every question, so `overdub dev` can wait for the first one and compile only for that. The last build here goes first if there is one, because then nobody has to open the app before Gradle starts.

There is no second mechanism. Whatever hot reload shows is what users will get, and every bug that it finds is one less in updates.

## Consequences

- It needs no special JVM, no debugger and no new machine code, so it works on real iPhones. It was tried on the desktop, on an Android phone, and on an iPhone 15 with iOS 27.
- On the desktop and on Android other tools are more mature: they know several modules and belong to the IDE. Whoever builds only for those should use them.
- Every reload compiles the whole module, because Overdub compares all of it. That is most of the waiting time.
- `overdub-dev` runs any code that the server sends, without a signature. It must never be part of a store build.
- The status was *proposed* until 2026-12-24, when it was tried on an iPhone, the main reason to have it.
