# Overdub

Over-the-air updates for Compose Multiplatform apps, written in nothing but Kotlin.

Your app ships fully native. An update replaces only the functions you changed and runs them in a small interpreter; everything else stays native. In music, an overdub is a new part recorded over a finished track that itself stays untouched.

> [!WARNING]
> Overdub is an experiment. It has only been tried in test builds of a few apps, on Android on one physical phone and on iOS only in the simulator, and its Kotlin API, compiler options and patch format will change. Do not ship it in an app people rely on.

## How it works

1. **Store build.** A Kotlin compiler plugin runs after the Compose compiler. It puts a cheap check at the start of every app function, generates direct calls to the library API that later updates may use, and writes a manifest of the build.
2. **Patch build.** The plugin compiles the changed source, compares it with the manifest and writes only new and changed functions as bytecode.
3. **On the device.** The runtime loads the patch. A patched function runs in the interpreter, on the same heap, the same objects and the same Compose runtime as the native code, so `remember`, state and animations work as usual.

There is no JavaScript engine, no second heap and no downloaded native code. If the plugin cannot translate a change, or the installed app has no entry point for a call, the patch build fails and names the file and line.

## Modules

| Path | Content |
|---|---|
| `overdub-gradle` | Gradle plugin that sets all of this up in an app |
| `overdub-compiler` | Kotlin compiler plugin: instruments the store build, writes patches |
| `overdub-runtime` | Interpreter and loader for JVM, Android, iOS and macOS |
| `overdub-templates` | Sources compiled into the app, so that patches can inline small library functions |
| `surface` | Library API that patches may use, one entry per line |

## Use it in an app

Nothing is published yet, so include a checkout of this repository in `settings.gradle.kts`:

```kotlin
pluginManagement { includeBuild("../overdub") }
rootProject.name = "MyApp"
includeBuild("../overdub")
```

Apply the plugin to the module with your shared code, next to the Kotlin Multiplatform and Compose plugins:

```kotlin
plugins { id("at.quickme.overdub") }

overdub { release = "1.4.0" } // the version in the store
```

Every normal build is now a store build. It writes `overdub/<release>/<target>.manifest` and a list of the libraries. Commit both for every release.

An update can only call library functions the store build has an entry point for. The plugin generates them for the lists in `surface/` and for the public API of every Kotlin library package the app already uses. Of Java, C and Objective-C libraries it takes only the classes that the app uses. Libraries that the code is only compiled against (`compileOnly`) are left out, and so are the files of your app that use them, because the finished app may not contain them.

To make an update, change the code, keep `release` at the version in the store, and compile with:

```sh
./gradlew :shared:compileKotlinDesktop -Poverdub.mode=patch
```

The update is `build/overdub/<target>/patch.bin`, and `report.txt` next to it lists what it contains. The build fails if the change cannot be an update, for example after a library upgrade. If your build generates code that depends on how you call Gradle, such as a debug flag, make sure an update build generates the same code as the store build. Otherwise that code counts as changed.

The app loads an update before its UI starts:

```kotlin
Overdub.install(Overdub.parse(bytes, 0, OverdubApp)) // at.quickme.overdub.app.OverdubApp is generated
```

**Check a signature first.** `parse` refuses patches for another build, but it does not verify who made them. Whoever can hand your app a patch can run code in it.

### What an update can change

- **Functions and properties:** any change, and new ones.
- **Fields and constructors of a class:** the class stays the one that native code knows. Its new fields live in the update, so only the code that uses them runs in the interpreter.
- **New overridable members of a class or an interface:** the class stays as well. Only the update calls them, and it finds the right version for every object.
- **Other changes to a class:** if its supertypes or the type of a field change, or it now overrides a function that it only inherited before, an interpreted class replaces it, together with all code that mentions it. That works, but the update gets larger. The same goes for a `fun interface` with other members.
- **Start values of top-level properties and objects:** they are computed when the update first reads them. Overdub refuses an update where that could give another result than a start of the new version.
- **Texts:** new and changed ones.

### Test an app

`-Poverdub.mode=force` builds the app and an update that contains every function. Run your tests with that update installed: they have to pass just like without it.

## Compiler options

The Gradle plugin sets these. Plugin ID `at.quickme.overdub`, ordered after `androidx.compose.compiler.plugins.kotlin`:

| Option | Meaning |
|---|---|
| `mode` | `host` for the store build, `patch` for an update, `force` for a test patch with every function |
| `host` | Name of the host object, such as `com.example.Host` |
| `manifest` | File the store build writes and the patch build reads. Keep it for every release |
| `out` | Patch file |
| `report` | Optional text file that lists what the patch contains |
| `keep` | Regular expression for files and classes that always stay native |
| `full` | `1` puts the whole module into the patch instead of only the changes |
| `resources` | Directory with the text files that Compose prepares, for patches |

Plugin ID `at.quickme.overdub.surface`, ordered before the Compose compiler, takes `host`, `surface` (a file from `surface/`) and `libraries`. With `libraries=off`, updates can use only what that file lists and what the app already calls, which makes the store build smaller.

## Develop

You need JDK 17 or newer. Building the runtime for iOS also needs a Mac with Xcode.

```sh
./gradlew :overdub-compiler:test :overdub-gradle:test
```

[`PatchTest`](overdub-compiler/src/test/kotlin/at/quickme/overdub/compiler/PatchTest.kt) builds small apps, patches them and compares the result with a native build of the new version.

## Known limits

- One Gradle module per app. Code in other modules is treated as a library.
- The patch build needs the same Kotlin version and plugin as the store build.
- A patch can contain new and changed Compose texts, but no other resources and no libraries or native code. Texts have to be read through the accessors that Compose generates, and the installed app needs a version of Compose with the internal function `getStringItem` (1.13 has it). Otherwise the patch is refused.
- An update can call the public functions of the library packages that the installed app uses, not those of other packages. Of library functions with more than six optional parameters, only the most common combinations are available, except for `copy` and the text styles of Compose. Otherwise the patch is refused, and the message names the function.
- Installing into a running app (`live = true`) can lose the entries of a changed top-level list. Prefer the next start.
- A class that an update replaces cannot be a type argument of a library function such as Koin's `single<T>()`. Such an update is refused.
- `@Volatile` has no effect in classes that exist only in an update, and on fields that an update adds.
- Code outside the module, such as Swift, can still call a constructor that an update changed. Such an object lacks the new fields, and reading one throws an exception that says so.
- On the JVM and Android, the `val` fields of your classes are not `final` in the store build, because an update has to be able to set them. If threads share an object without any synchronization, they lose the guarantee that `final` gives.
- Heavy calculations in patched functions are several times slower than native code.
- Kotlin's compiler plugin API is unstable, so every Kotlin release needs a new version of Overdub. This one is for Kotlin 2.5.0.

App stores have their own rules about downloaded code. Read them before you use this.

## License

[Apache License, Version 2.0](LICENSE). `overdub-templates` follows inline functions of the Kotlin standard library and Compose, both under the same license.
