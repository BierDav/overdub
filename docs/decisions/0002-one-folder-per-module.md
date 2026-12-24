# ADR 0002: One folder per published module

- **Status:** accepted
- **Date:** 2026-12-23

## Context

The prototype had modules, a folder with sources that are compiled into apps (`overdub-templates`) and a folder with data (`surface`) next to each other. From the outside nobody could tell which of them they need.

Exposed keeps its modules at the top level, each named after the artifact it publishes: `exposed-core`, `exposed-jdbc`. Whatever is not published has a folder that says what it is for, such as `samples`.

## Decision

A folder that starts with `overdub-` at the top level is a module, and its name is the name of the artifact:

| Module | Who needs it |
| --- | --- |
| `overdub-gradle-plugin` | the build of an app |
| `overdub-compiler` | the Gradle plugin adds it to the Kotlin compiler |
| `overdub-runtime` | the finished app |
| `overdub-dev` | debug builds of the app, for hot reload |
| `overdub-cli` | whoever publishes updates |

- The templates belong to the compiler: they exist only because the compiler can put inline functions into an update. They are in `overdub-compiler/src/templates`.
- The list of library functions is gone ([ADR 0003](0003-packages-instead-of-a-function-list.md)).
- What the module builds share is in `build-logic`, as plugins with a name. A build file says only what is special about its module.
- `samples` holds apps with a build of their own. They use Overdub like any other app does, so they also test the way it is included.

## Consequences

- `overdub-dev` is separate from the runtime so that a store build cannot contain it by accident: it runs whatever a server sends.
- The runtime and the compiler share the instruction set as source, not as a module. An app does not need to know the compiler, and the compiler must not bring the runtime along.
