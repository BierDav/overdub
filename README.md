# Overdub

Over-the-air updates for Compose Multiplatform apps, written in nothing but Kotlin.

Your app ships fully native. An update replaces only the functions you changed and runs them in a small interpreter; everything else stays native. In music, an overdub is a new part recorded over a finished track that itself stays untouched.

> [!WARNING]
> Overdub is an experiment. It has never run on a physical phone, and its Kotlin API, compiler options and patch format will change. Do not ship it in an app people rely on.

## How it works

1. **Store build.** A Kotlin compiler plugin runs after the Compose compiler. It puts a cheap check at the start of every app function, generates direct calls to the library API that later updates may use, and writes a manifest of the build.
2. **Patch build.** The plugin compiles the changed source, compares it with the manifest and writes only new and changed functions as bytecode.
3. **On the device.** The runtime loads the patch. A patched function runs in the interpreter, on the same heap, the same objects and the same Compose runtime as the native code, so `remember`, state and animations work as usual.

There is no JavaScript engine, no second heap and no downloaded native code. If the plugin cannot translate a change, or the installed app has no entry point for a call, the patch build fails and names the file and line.

## Modules

| Path | Content |
|---|---|
| `overdub-compiler` | Kotlin compiler plugin: instruments the store build, writes patches |
| `overdub-runtime` | Interpreter and loader for JVM, iOS and macOS |
| `overdub-templates` | Sources compiled into the app, so that patches can inline small library functions |
| `surface` | Library API that patches may use, one entry per line |

## Try it

You need JDK 17 or newer. Building the runtime for iOS also needs a Mac with Xcode.

```sh
./gradlew :overdub-compiler:test
```

[`PatchTest`](overdub-compiler/src/test/kotlin/at/quickme/overdub/compiler/PatchTest.kt) builds small apps, patches them and compares the result with a native build of the new version. It is also the best example of how to call the plugin, because there is no Gradle plugin yet.

An app needs one object that the compiler fills in:

```kotlin
object Host : OverdubHost() {
    override val hostId: String get() = ""
    override val nFns: Int get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}
```

It loads a patch before the UI starts:

```kotlin
Overdub.install(Overdub.parse(bytes, 0, Host))
```

**Check a signature first.** `parse` refuses patches for another build, but it does not verify who made them. Whoever can hand your app a patch can run code in it.

## Compiler options

Plugin ID `at.quickme.overdub`, ordered after `androidx.compose.compiler.plugins.kotlin`:

| Option | Meaning |
|---|---|
| `mode` | `host` for the store build, `patch` for an update, `force` for a test patch with every function |
| `host` | Name of the host object, such as `com.example.Host` |
| `manifest` | File the store build writes and the patch build reads. Keep it for every release |
| `out` | Patch file |
| `report` | Optional text file that lists what the patch contains |
| `keep` | Regular expression for files and classes that always stay native |
| `full` | `1` puts the whole module into the patch instead of only the changes |

Plugin ID `at.quickme.overdub.surface`, ordered before the Compose compiler, takes `host` and `surface`, a file from `surface/`.

## Known limits

- One Gradle module per app. Code in other modules is treated as a library.
- The patch build needs the same Kotlin version and plugin as the store build.
- A patch cannot add libraries, native code or changed resource files. Changed Compose string resources are refused.
- Installing into a running app (`live = true`) can lose the entries of a changed top-level list. Prefer the next start.
- Heavy calculations in patched functions are several times slower than native code.
- Kotlin's compiler plugin API is unstable, so every Kotlin release needs a new version of Overdub. This one is for Kotlin 2.5.0.

App stores have their own rules about downloaded code. Read them before you use this.

## License

[Apache License, Version 2.0](LICENSE). `overdub-templates` follows inline functions of the Kotlin standard library and Compose, both under the same license.
