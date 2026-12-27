# ADR 0004: Kotlin's own tests decide whether the interpreter is right

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-27. CI runs whole compilation batches in parallel jobs.

## Context

An update must behave exactly like a new native version. Tests that we write ourselves only check what we thought of, and the mistakes are in what we did not think of.

JetBrains tests the Kotlin compiler with thousands of small programs, the *box tests*. Each has a function `box()` that returns `"OK"`. They cover the language far better than we ever could, and every compiler bug they had left a program behind.

## Decision

`:overdub-compiler:conformanceTest` downloads the box tests of the Kotlin version that Overdub is built for and does this with every program:

1. Compile and run it **without** Overdub. If it does not return `"OK"` in our setup, it cannot tell us anything and is left out.
2. Compile it as a store build and run it **natively**. This checks that the instrumented app still works.
3. Build an update that contains **every** function, install it and run it again. This checks the interpreter.

What does not work yet is in [`known-failures.txt`](../../modules/compiler/src/conformanceTest/known-failures.txt), grouped by reason. The test fails if a program outside the list breaks, and also if one from the list starts to work. So the list is always true.

A mistake that a real app shows becomes a program of our own in [`programs`](../../modules/compiler/src/conformanceTest/programs), if no box test covers it.

## Consequences

- The first run found bugs that no test of ours and no app had shown.
- The suite takes a few minutes, so it has its own Gradle task. CI divides the batches between two jobs.
- The first run in a checkout needs the network. The programs are not copied into this repository.
- A new Kotlin version brings its own tests, which show what the new compiler does differently.
- The programs cover the language, not Compose and not updates of a running app. Those have tests of their own, see [docs/testing.md](../testing.md).
