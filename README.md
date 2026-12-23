<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo/logo-full-dark.svg">
    <img src="assets/logo/logo-full.svg" alt="Overdub" height="96">
  </picture>
</h1>

Over-the-air updates for Compose Multiplatform apps, written in nothing but Kotlin.

Your app ships fully native. An update replaces only the functions you changed and runs them in a small interpreter; everything else stays native. In music, an overdub is a new part recorded over a finished track that itself stays untouched.

> [!WARNING]
> Overdub is an experiment. It has only been tried in test builds of a few apps, on Android on one physical phone and on iOS only in the simulator, and its Kotlin API, compiler options and update format will change. Do not ship it in an app people rely on.

## How it works

1. **Store build.** A Kotlin compiler plugin runs after the Compose compiler. It puts a cheap check at the start of every app function, generates direct calls to the library API that later updates may use, and writes a manifest of the build.
2. **Update build.** The plugin compiles the changed source, compares it with the manifest and writes only new and changed functions as bytecode.
3. **On the device.** The runtime loads the update. A changed function runs in the interpreter, on the same heap, the same objects and the same Compose runtime as the native code, so `remember`, state and animations work as usual.

There is no JavaScript engine, no second heap and no downloaded native code. If the plugin cannot translate a change, or the installed app has no entry point for a call, the update build fails and names the file and line.

## Modules

| Module | Content |
|---|---|
| [`overdub-gradle-plugin`](overdub-gradle-plugin) | Gradle plugin that sets all of this up in an app |
| [`overdub-compiler`](overdub-compiler) | Kotlin compiler plugin: instruments the store build, writes updates |
| [`overdub-runtime`](overdub-runtime) | Interpreter and loader for JVM, Android, iOS and macOS |
| [`overdub-cli`](overdub-cli) | Command line tool: keys, publishing, inspecting, hot reload |
| [`overdub-dev`](overdub-dev) | Hot reload in debug builds of an app |

[`samples/counter`](samples/counter) is a small app for the desktop, Android and the iOS Simulator with all of it. [`docs`](docs/decisions/index.md) explains why things are the way they are.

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

Every normal build can now take updates. For the one that goes to the store, run this and commit the folder `overdub/1.4.0` that it writes. No update of this release is possible without it:

```sh
./gradlew overdubRelease
```

A computer keeps only the targets that it can build. For iOS that is a Mac.

To make an update, change the code, keep `release` at the version in the store, and run this with the name of the target:

```sh
./gradlew :shared:overdubUpdateIosArm64 -Poverdub.mode=patch
```

The update is `build/overdub/patch/<target>/update.ovd`, and `report.txt` next to it lists what it contains. The build fails if the change cannot be an update, for example after a library upgrade. If your build generates code that depends on how you call Gradle, such as a debug flag, make sure an update build generates the same code as the store build. Otherwise that code counts as changed.

### Bring it to the app

Build the command line tool with `./gradlew :overdub-cli:installDist`. You find it in `overdub-cli/build/install/overdub/bin/overdub`.

```sh
overdub keygen                                                # once; prints the public key
overdub publish update.ovd --key overdub.key --to public/     # signs it
overdub inspect update.ovd                                    # what is in it?
overdub withdraw <build> --from public/                       # back to the shipped app
```

`public/` is a folder of plain files that any web server can serve. The app asks for `<build>/latest`, which holds the name of the current update or nothing, and downloads that file. It loads the update before its UI starts:

```kotlin
import at.quickme.overdub.app.OverdubApp // generated, OverdubApp.hostId is <build>

Overdub.install(Overdub.open(bytes, PUBLIC_KEY, OverdubApp))
```

`open` throws a `PatchError` if the update is damaged, for another build or not signed with your key. `parse` does the same without a signature. Use it only for files that nobody else can change, because an update can do everything that your app can.

Overdub does not download or store updates for you yet, and it does not go back by itself if an update crashes the app.

### Library functions in updates

An update can only call library functions that the store build has an entry point for. The plugin generates them for Compose, coroutines, the core of the standard library, and every Kotlin library package that the app already uses. More of them:

```kotlin
overdub { api.addAll("kotlin.io", "com.example.charts/PieChart") } // a package, or one class or function
```

Of Java, C and Objective-C libraries it takes only the classes that the app uses. Libraries that the code is only compiled against (`compileOnly`) are left out, and so are the files of your app that use them, because the finished app may not contain them.

### What an update can change

- **Functions and properties:** any change, and new ones.
- **Fields and constructors of a class:** the class stays the one that native code knows. Its new fields live in the update, so only the code that uses them runs in the interpreter.
- **New overridable members of a class or an interface:** the class stays as well. Only the update calls them, and it finds the right version for every object.
- **Other changes to a class:** if its supertypes or the type of a field change, or it now overrides a function that it only inherited before, an interpreted class replaces it, together with all code that mentions it. That works, but the update gets larger. The same goes for a `fun interface` with other members.
- **Start values of top-level properties and objects:** they are computed when the update first reads them. Overdub refuses an update where that could give another result than a start of the new version.
- **Texts:** new and changed ones.

### Test an app

`-Poverdub.mode=force` builds the app and an update that contains every function. Run your tests with that update installed: they have to pass just like without it.

## Hot reload

The same updates can show every saved change in the running app, with its state. Add `overdub-dev` to your **debug build only** and put this around your UI:

```kotlin
OverdubDev(OverdubApp) { App() }
```

Start the app, then run `overdub dev` next to it. With the small sample a change takes 1 to 3 seconds. This was tried on the desktop and once on an Android phone, not yet on iOS. [The proposal](docs/proposals/hot-reload.md) says how it works, what is missing, and which other tools there are.

## Compiler options

The Gradle plugin sets these. Plugin ID `at.quickme.overdub`, ordered after `androidx.compose.compiler.plugins.kotlin`:

| Option | Meaning |
|---|---|
| `mode` | `host` for the store build, `patch` for an update, `dev` for hot reload, `force` for a test update with every function |
| `host` | Name of the host object, such as `com.example.Host` |
| `manifest` | File the store build writes and the update build reads. Keep it for every release |
| `out` | The update |
| `label` | Name of the release, for people |
| `report` | Optional text file that lists what the update contains |
| `keep` | Regular expression for files and classes that always stay native |
| `full` | `1` puts the whole module into the update instead of only the changes |
| `resources` | Directory with the text files that Compose prepares, for updates |
| `absent` | File with packages that the finished app may not contain |

Plugin ID `at.quickme.overdub.surface`, ordered before the Compose compiler, takes `host`, `absent`, `api` (a package, or `package/Name`; can be given more than once) and `libraries`. With `libraries=off`, updates can use only the packages that every store build offers and what the app already calls, which makes the store build smaller.

## Develop

You need JDK 17 or newer. Building the runtime for iOS also needs a Mac with Xcode.

```sh
./gradlew :overdub-compiler:test             # small apps that get updates
./gradlew :overdub-compiler:conformanceTest  # Kotlin's own tests, native and interpreted
./gradlew spotlessApply detekt               # format and check
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [docs/testing.md](docs/testing.md). 6,684 programs, almost all of them Kotlin's own tests, give the same result in the interpreter. 46 do not yet, and each of those is [listed with its reason](overdub-compiler/src/conformanceTest/known-failures.txt).

## Known limits

- The store build gets bigger by more than half a megabyte, because of the entry points for updates.
- An old update stays valid for its build. Whoever controls your web server can offer it again, so use HTTPS.
- An iOS app links every Objective-C class that your code names, also if it is only the type of a parameter, and those that offered functions of Kotlin libraries use. If a class is newer than the oldest iOS you support, the app may not start there.
- One Gradle module per app. Code in other modules is treated as a library.
- The update build needs the same Kotlin version and plugin as the store build.
- An update can contain new and changed Compose texts, but no other resources and no libraries or native code. Texts have to be read through the accessors that Compose generates, and the installed app needs a version of Compose with the internal function `getStringItem` (1.13 has it). Otherwise the update is refused.
- An update can call the public functions of the packages that the store build offers, not those of others. Of library functions with more than six optional parameters, only the most common combinations are available, except for `copy` and the text styles of Compose. Otherwise the update is refused, and the message names the function.
- Installing into a running app (`live = true`) can lose the entries of a changed top-level list. Prefer the next start.
- A class that an update replaces cannot be a type argument of a library function such as Koin's `single<T>()`. Such an update is refused.
- `@Volatile` has no effect in classes that exist only in an update, and on fields that an update adds.
- Code outside the module, such as Swift, can still call a constructor that an update changed. Such an object lacks the new fields, and reading one throws an exception that says so.
- On the JVM and Android, the `val` fields of your classes are not `final` in the store build, because an update has to be able to set them. If threads share an object without any synchronization, they lose the guarantee that `final` gives.
- Heavy calculations in changed functions are several times slower than native code.
- Kotlin's compiler plugin API is unstable, so every Kotlin release needs a new version of Overdub. This one is for Kotlin 2.5.0.

App stores have their own rules about downloaded code. Read them before you use this.

## License

[Apache License, Version 2.0](LICENSE). `overdub-compiler/src/templates` follows inline functions of the Kotlin standard library and Compose, both under the same license.
