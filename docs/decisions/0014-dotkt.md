# ADR 0014: DotKt runs the same updates on the CLR

- **Status:** accepted
- **Date:** 2026-12-25

## Context

DotKt runs Kotlin compiler plugins before translating Kotlin IR to .NET assemblies. The CLR preserves generic types at runtime. Hosts differ in whether they allow dynamic code generation.

## Decision

Use the existing plugin, signed update format and shared Kotlin runtime. A NuGet package supplies the runtime, compiler plugin and MSBuild targets. A CLR option identifies the toolchain in the manifest and selects CLR handling of typed arrays and field access.

On entry from native code, the CLR runtime can compile a straight-line sequence of integer operations to a .NET expression delegate. It checks the host capabilities and app switch first. Unsupported functions run in the interpreter. A weak cache associates each delegate with its function in the update.

## Consequences

The same signed update works in both execution modes. An eligible function pays for compilation on its first call. Functions with handlers, synchronization or suspension continue through the interpreter. The CLR build offers a small set of library APIs by default. Direct field access through a generic star projection has no corresponding CLR field and is unavailable to updates.
