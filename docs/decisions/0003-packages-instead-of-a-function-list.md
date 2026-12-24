# ADR 0003: Library packages instead of a list of functions

- **Status:** accepted
- **Date:** 2026-12-23

## Context

An update can only call library functions that the store build has an entry point for. The app itself uses only a few of them, so the store build needs more: an update should be able to use a `Slider` even if there was none before.

The prototype read them from `surface/compose-1.13.txt`, a list with 4,446 entries, one for every class and function. It had to be made again for every version of Compose, a missing line showed up only when an update was refused, and nobody could check it by reading it.

## Decision

The list is now a page of **package names** in [`LibraryApi.kt`](../../modules/compiler/src/main/kotlin/at/quickme/overdub/compiler/host/LibraryApi.kt): Compose, coroutines and the core of the standard library. The compiler plugin looks up what is public in them, in the versions that the app really has.

- Every package of a Kotlin library that the app already uses is added by itself.
- An app adds more with `overdub { api.add("kotlin.io") }`, or a single function with `kotlin.io/println`.
- Single names remain only where a whole package would be wrong: Apple's frameworks (a class from a newer iOS would keep the app from starting on an older one), serialization, and types that are built into the compiler.

## Consequences

- A new version of Compose needs no new list.
- An iOS app links every Objective-C class that it names, even if it never creates one. Classes that it only inherits in the functions of a delegate do not count: there may be one of a newer iOS among them, and then the app would not start on an older one.
- The store build gets a little bigger. Measured with `samples/counter` for the JVM, all classes of the app:

  | | Classes | Zipped | Entry points |
  | --- | --- | --- | --- |
  | without Overdub | 0.1 MB | 38 KB | |
  | with the old list | 2.6 MB | 664 KB | 18,842 |
  | with packages | 2.6 MB | 692 KB | 19,641 |

  The time to build it did not differ clearly (5 to 8 seconds on a busy computer, 2 to 3 without Overdub).
- The table also shows what Overdub costs at all: more than half a megabyte, however small the app is. `libraries=off` in the compiler plugin makes it smaller, but then updates can use much less.
- R8 cannot remove entry points, because an update may need any of them.
