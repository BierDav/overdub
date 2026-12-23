# ADR 0001: Updates are interpreted on the app's own heap

- **Status:** accepted (written down afterwards, the prototype already worked this way)
- **Date:** 2026-12-23

## Context

A Compose Multiplatform app is native code. To change it without a new version in the store, something has to run code that was not there when the app was built. iOS does not let an app make memory executable, so downloaded native code is out of the question there.

The usual way out is a JavaScript engine next to the app. It brings a second heap, a bridge between the two, and a second UI framework or a copy of Compose. State cannot move from one side to the other.

## Decision

Overdub compiles changed functions to bytecode of its own and runs them in a small interpreter written in Kotlin.

- The compiler plugin runs **after** the Compose compiler. The interpreter therefore sees plain function calls and needs to know nothing about Compose.
- Interpreted code works on the **same objects** as native code. A composable from an update sits in the same composition, `remember` finds the same values, and native code can call interpreted code and the other way round.
- The store build puts a check at the start of every app function. Without an update it reads one field and goes on.
- Whatever cannot be translated or reached **fails the build of the update**, with file and line. It never fails on the device.

## Consequences

- Only what changed gets slower. Heavy calculations in changed functions are several times slower than native code.
- The plugin depends on the compiler's internal representation, which changes with every Kotlin release. Every release needs a new version of Overdub.
- An update can only call library functions that the store build has an entry point for ([ADR 0003](0003-packages-instead-of-a-function-list.md)).
- The interpreter has to behave exactly like Kotlin. That is a big promise, so it is tested against Kotlin's own tests ([ADR 0004](0004-kotlins-own-tests.md)).
