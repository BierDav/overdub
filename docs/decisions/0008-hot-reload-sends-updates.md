# ADR 0008: Hot reload sends updates to the running app

- **Status:** proposed
- **Date:** 2026-12-23

## Context

Compose Hot Reload from JetBrains exchanges classes in the running app, on the desktop and as an experiment on Android. Other tools load new machine code in the iOS Simulator. None of them works on a real iPhone, because it runs only machine code that was signed before. Overdub can already replace functions in a running app without any new machine code. [The proposal](../proposals/hot-reload.md) compares them.

## Decision

Hot reload is an update like any other, made and delivered faster:

- The mode `dev` compares the source with the **last normal build on this computer** instead of a release.
- `overdub dev` runs Gradle continuously and offers every new update to the running apps over HTTP.
- `OverdubDev { … }` from `overdub-dev` waits for updates in the app, installs them and lets Compose run the changed functions again. State stays where it can.

There is no second mechanism. Whatever hot reload shows is what users will get, and every bug that it finds is one less in updates.

## Consequences

- It needs no special JVM, no debugger and no new machine code, so nothing speaks against real iPhones. So far it was tried on the desktop, once on an Android phone, and as machine code in a test on macOS, but **not on iOS**.
- On the desktop and on Android other tools are more mature: they know several modules and belong to the IDE. Whoever builds only for those should use them.
- Every reload compiles the whole module, because Overdub compares all of it. That is most of the waiting time.
- `overdub-dev` runs any code that the server sends, without a signature. It must never be part of a store build.
- The status stays *proposed* until it has been tried on an iPhone, the main reason to have it.
