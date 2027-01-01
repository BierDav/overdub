# Kotlin versions

Apply `at.quickme.overdub` as in [Use it in an app](../README.md#use-it-in-an-app).
The Gradle plugin reads the Kotlin compiler version of the project and adds the
matching compiler plugin from the same Overdub release.

| Kotlin compiler | Artifact in the Overdub Maven repository |
| --- | --- |
| 2.5.0 | `at.quickme.overdub:overdub-compiler` |
| 2.4.21 | `at.quickme.overdub:overdub-compiler-kotlin24` |

These are exact versions. Even a patch release can change the compiler APIs
that Overdub uses. Gradle stops with the supported versions if there is no
match. Keep the Kotlin Multiplatform and Compose compiler plugins on the same
version. Setting the Kotlin language level alone does not change the compiler.

## Updating an app in the store

Build each update with the Kotlin version that produced the store build. The
[kept manifest](decisions/0006-releases-are-kept-on-purpose.md) records the
compiler version, the version of Overdub and a hash of its compiler plugin. The
update build checks them. A newer version of Overdub can update the app if it
[has the same format](decisions/0024-another-version-of-the-plugin.md). To move from 2.4.21 to 2.5.0, give the app a new
release, run `overdubRelease` and ship a new store build. Keep the old build
settings with the old manifest for any further updates to that release.

## Array constructor references with 2.4.21

With Kotlin 2.4.21, an update is refused with file and line if it changes a
function with a reference to an array constructor that takes a start value for
each element, such as `make(::Array)` or `make(::IntArray)`. Write a lambda
instead: `make { size, init -> Array(size, init) }`. Functions that the update
does not change can keep the reference. So can every function with Kotlin 2.5.0.

The [known limits](../README.md#known-limits) of references to functions apply to
both versions.

## Building the plugins and runtime

Build the shared runtime and hot reload libraries with the oldest supported
Kotlin version. Kotlin/Native 2.5.0 can read libraries produced by 2.4.21.
The reverse fails at compile time, including for the C interop libraries.
The [2.5 build](../modules/compiler/build.gradle.kts) selects its own compiler
so that the default plugin and conformance suite still use Kotlin 2.5.0.

Both artifacts share the compiler sources and instruction set. The
[2.4 build](../modules/compiler-kotlin24/build.gradle.kts) uses the 2.4.21
compiler and its APIs, with a small adapter for Kotlin/Native library paths.
The [version catalog](../gradle/libs.versions.toml) supplies the exact versions
to the builds and the [Gradle plugin](../modules/gradle-plugin/src/main/resources/overdub-compilers.txt).

Run the published plugin tests from the repository root.

```sh
./gradlew :overdub-gradle-plugin:test --tests '*OverdubPluginTest*' --tests '*EarlierKotlinTest*' --tests '*PublishedFilesTest*' --tests '*NativeAppTest*'
```

The JVM fixtures compile a Compose app, keep its release, build an update and
run the original app with the update installed. One of them compares references
to functions with Kotlin 2.4.21, because the conformance suite only runs with
2.5.0. The tests also check that the
release repository includes both compiler plugins and that an unsupported
compiler fails the build. On a Mac the tests also link and update an Apple
silicon executable with each compiler.
