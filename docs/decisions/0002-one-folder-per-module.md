# ADR 0002: One folder per published module

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-30. [Compiler plugins](../kotlin-versions.md) for two Kotlin versions share sources but have separate artifacts.
- **Changed:** 2026-12-24. The modules are in `modules`, their folders have no prefix any more, and the compiler has packages.

## Context

The prototype had modules, a folder with sources that are compiled into apps (`overdub-templates`) and a folder with data (`surface`) next to each other. From the outside nobody could tell which of them they need.

Exposed keeps its modules at the top level, each named after the artifact it publishes: `exposed-core`, `exposed-jdbc`. Whatever is not published has a folder that says what it is for, such as `samples`. We did the same at first. But the prefix only repeats the name of the repository, and without it the modules were scattered among the other folders: `compiler` next to `config`, and `gradle-plugin` next to `gradle`.

## Decision

Every module has a folder of its own in `modules`. The artifact has the same name with `overdub-` in front, because it stands next to those of other projects:

| Folder in `modules` | Artifact and Gradle project | Who needs it |
| --- | --- | --- |
| `gradle-plugin` | `overdub-gradle-plugin` | the build of an app |
| `compiler` | `overdub-compiler` | the Gradle plugin adds it to the Kotlin compiler |
| `compiler-kotlin24` | `overdub-compiler-kotlin24` | the Gradle plugin selects it for Kotlin 2.4.21 |
| `runtime` | `overdub-runtime` | the finished app |
| `dev` | `overdub-dev` | debug builds of the app, for hot reload |
| `cli` | `overdub-cli` | whoever publishes updates |

`settings.gradle.kts` connects the two. The Gradle projects keep the long name: publishing uses it, and so do apps that include this repository as a build.

- The templates belong to the compiler: they exist only because the compiler can put inline functions into an update. They are in `modules/compiler/src/templates`.
- The list of library functions is gone ([ADR 0003](0003-packages-instead-of-a-function-list.md)).
- What the module builds share is in `build-logic`, as plugins with a name. A build file says only what is special about its module.
- Inside of a module, packages follow the work. The compiler has `host` for the store build, `patch` for the update build, and `codegen` for the bytecode, which knows nothing about the other two except for the list of absent libraries. The runtime stays one package: apps import it, and generated code calls it by name.
- `samples` holds apps with a build of their own. They use Overdub like any other app does, so they also test the way it is included.

## Consequences

- A folder and its Gradle command have different names: `modules/cli` is built with `:overdub-cli:installDist`.
- `overdub-dev` is separate from the runtime so that a store build cannot contain it by accident: it runs whatever a server sends.
- The runtime and the compiler share the instruction set as source, not as a module. An app does not need to know the compiler, and the compiler must not bring the runtime along.
