# Changelog

Until 1.0 every version can break the format of updates and manifests. From beta.10 on, a later version can update an app in the store as long as the format and the Kotlin version stay the same ([ADR 0024](docs/decisions/0024-another-version-of-the-plugin.md)).

## Unreleased

## 0.1.0-beta.11 (2027-01-02)

**Make a new store build with this version before you rely on updates.** An app that was built by 0.1.0-beta.10 or before has mistakes that no update can repair; the entries below say which. Updates for such an app still work, and this version finds or refuses more of what went wrong there. Overdub now also keeps your signing keys safe.

*Migration:* update the deployment server first, after a backup of its database, then the plugin, the runtime and the CLI together. See [the notes for the server](server/README.md).

### Keys

- **Overdub keeps your signing keys safe.** `overdub keygen` now encrypts both keys into `overdub.keys` and shows a recovery code for each. With `--server`, the deployment server stores that file, so it is in every backup of its database, and the server cannot open it. After the loss of a computer, `overdub key restore` and a code bring the key back, and `openssl` can do it without Overdub. For keys that you have already, also only one, there is `overdub key save`. Nothing in the app changes. See [the two keys](README.md#the-two-keys).
  *Migration:* `overdub keygen` needs a terminal and writes no `overdub.backup.key` any more. Scripts that need a key for a test use `overdub keygen --one`. The deployment server gets a new table at its first start. See [the notes for the server](server/README.md#the-signing-keys).
- **Recovery codes can go straight into a safe store,** so that nobody has to see them. `overdub keygen`, `key save` and `key next` take a command that stores the code and one that prints it again, for each of the two codes: `--store-code`, `--read-code`, `--store-backup-code` and `--read-backup-code`. `key check` and `key restore` take `--read-code`. A code counts only after it came back from its store and opened the file. Without these options, the codes still need a terminal. See [codes that nobody sees](README.md#codes-that-nobody-sees), also for what this gives up. Not on Windows.
- `overdub key check` fails if the copy does not have the backup key of your releases or your build file. It does not need the second code for that. Before, it said nothing.
- No command shows the token of the deployment server any more if it has a line break in it. A `--server` that is no address gets a clear message.
- **`overdub key check` compares the public keys in order** with the build file and the newest kept release. It used to pass when the build file still held trial keys. It now shows the difference and fails. It ignores comments and asks you to check values supplied by Gradle properties yourself. After `key next`, a new backup key can differ from the last release. See [the two keys](README.md#the-two-keys).
  *Migration:* Check the copy for the release you are building. Keep older copies for existing installations, even when they fail the check against the new build file.
- `overdub release` shows the public keys the build kept and reminds you to check them before uploading.
- With `--store-code`, Overdub reminds you to try the codes on another computer. A store that exists only on one computer is lost with it.
- **End a stolen key through a deployment server.** `overdub withdraw <builds> --key overdub.backup.key --retire-earlier-keys --server …` brings the shipped app back for everybody at once, also after a rollout with `--no-undo` or with a number that is far ahead. The README has [one list for that day](README.md#when-a-key-is-stolen).
  *Migration:* update the deployment server to this version first, an older one refuses a withdrawal. At its first start it adds three columns and five indexes to its database. Nobody gets an update any more that an earlier server has taken with a number far ahead. See [the notes for the server](server/README.md).
- **An app reports an update that is signed with an ended key.** The event is `REFUSED` and has the number of the update, normally once for each one. Before, it was `UP_TO_DATE`, so nobody heard that somebody may be using a stolen key. Such an update never ran, and that stays so. This needs a new store build.
- An update that reads `OverdubApp.publicKeys` or calls `OverdubApp.start` gets the keys of the installed app. Before, it brought those of the build file at that time, and was refused if the build file had none, for example because only the store build gets them from a property. This needs a new store build. For an app in the store with 0.1.0-beta.10 or before, build the update with the keys of its store build, as before.

### Saved state on Android

- **Android can restore an enum entry that an update adds.** After Android ends the process in the background, `rememberSaveable` and `SavedStateHandle` can restore the selection. If two versions have incompatible enums or classes, the app starts once without its saved values. A later update with the same entries and classes keeps them. See the [limits](README.md#known-limits) for fragments, enums with interfaces, files and intents.
  *Migration:* This needs a new store build and `OverdubApp.start` in `Application.onCreate`. When the build detects a value that the installed app cannot save, it refuses the update. Save the name of the entry instead.
- **An update is refused if it would crash on Android because of saved state.** If an update adds or changes an entry of an enum, and a screen has `rememberSaveable { mutableStateOf(Mode.ONE) }`, the app crashed at the start of the update and went back to the version before. The same goes for a `SavedStateHandle`, a `Bundle` or an `Intent`, and for an object of a `Serializable` or `Parcelable` class that the update changes: there the app crashed when it went into the background. Now the build refuses what it sees of that, names the place and says what to save instead, see [the limits](README.md#known-limits). This needs no new store build.

### References and listeners

- **A listener that an update removes is really gone.** If an update changes the function with `bus.remove(this::onEvent)` but not the one with `bus.add(this::onEvent)`, it now brings both, because a reference of the update is not equal to one of the installed app. Before, the build only warned. It still only warns if the app makes such a reference in a constructor, in an entry of an enum or in code with `keep`, and if `onEvent` is a public function of a library module, because other modules can use it as well. This needs no new store build.
- **With Kotlin 2.4.21, `bus.remove(::save)` finds its listener again if `save()` returns something and the bus takes a `() -> Unit`.** An update took two such references in different functions for different ones, without a word, so the listener stayed registered. The same happened if the function type leaves out a default value or a `vararg`, or suspends and the function does not. They are now equal, and if only one of the two functions changes, the update brings both or the build [warns](README.md#known-limits), as with Kotlin 2.5.0. This needs no new store build.
- **An app with a reference to an array constructor, such as `make(::Array)`, builds with Kotlin 2.4.21.** The store build ended in an internal error of the compiler. An update that changes a function with one is refused. Use [a lambda](docs/kotlin-versions.md#array-constructor-references-with-2421) there.
- **An update finds `::Handler` equal to another `::Handler` if that is a fun interface.** In an update, two functions with such a reference got different ones, without a word, so `bus.remove(::Handler)` did not find what `bus.add(::Handler)` had added. They are now equal. If only one of the two functions changes, the update brings both or the build [warns](README.md#known-limits), as for other references. This needs no new store build.
- With Kotlin 2.4.21, an update finds `::Many` as a `(String) -> Unit` and as an `(Array<String>) -> Unit` equal, like the app itself, if `Many` is a class with a `vararg`. The same goes for a function whose `vararg` has a default value, if the type also drops its result or suspends.

### Changes that reach the whole app

- **A change of what a constructor passes to `super(…)` now reaches everything that calls this constructor.** If an update changed `class Tax(net: Int) : Price(net * 2)` to `Price(net * 3)`, the installed app still ran the old code for `constructor() : this(5)` of `Tax`, for an entry `A(Tax(5))` of an enum, for `object One : Holder(Tax(5))` and for other arguments of `super(…)` and `this(…)`, and `overdub update` did not say so. This needs no new store build.
- **A changed default value of another module now also reaches calls of an override.** With `interface Policy { fun tax(rate: Int = 5): Int }` in one module and `object Local : Policy` in another, an entry `A(Local.tax())` of an enum kept the old value after an update, without a word. The same went for other code that the update does not bring itself, such as arguments of `super(…)`. This needs a new store build.
- **Two values that change places now reach all code.** If an update turned `val low = 1; val high = 2` into `val low = 2; val high = 1`, an entry `A(low * 10 + high)` of an enum and an argument of `super(…)` kept the old ones, without a word. This needs a new store build.
- **A text such as `"FunctionKeyMeta(…"` in an entry of an enum or an argument of `super(…)` is compared like any other.** The build took it for a note that Compose writes, so an update that changed it did nothing, without a word. This needs a new store build.
- **Two parameters of a constructor that change places now reach all code.** If an update turned `class Row(low: Int, high: Int) : Base(low)` into `class Row(high: Int, low: Int) : Base(low)`, the app kept the old order, without a word. The same went for arguments of `this(…)` and for the body of a secondary constructor. This needs a new store build.
- **Each type of array has a class and a check of its own.** An update that used `Array<Order>::class.java`, for example for Gson, could get the class of another array of the app. `x as? Array<Order>` took any array. Both are now right if the installed app has the same class or check, and refused with file and line if not. This needs a new store build: an app built by 0.1.0-beta.10 refuses both in the functions that an update changes. Use an `Array<*>` and check its elements.
- An update is refused if it moves an annotation that the app can read from `@property:` to `@field:`, or back. Before, reflection saw the old place, without a word. This needs a new store build.
- **An update is refused if it changes a type that a library reads with reflection.** That is the type of a property or result with an annotation such as `@GET` of Retrofit or `@SerializedName` of Gson, for example from `List<Song>` to `List<Album>`. `@Transient` that comes or goes and another order of repeated annotations are refused as well. So is another annotation on a file, or on a class inside of a function and its members. Before, the library went on with the old one, without a word. For the other properties of a `data class`, and for `@JvmField`, `@JvmStatic` and `@JvmOverloads`, the report has a note. This needs a new store build.
- **`object : TypeToken<List<Song>>() {}` of Gson and the `TypeReference` of Jackson no longer crash in an update.** An object that an update makes does not have the type in the `<…>`. The update is now refused if it changes the function with such an object, with a hint what to do instead. If only the type in the `<…>` changed, the app kept the old one, without a word. To notice that needs a new store build, the rest does not.
- `x as? Array<in String>` takes an `Array<Any>` again in an update. This needs no new store build.
- `emptyArray<Array<Order>>()` and `arrayOf<Array<Order>>()` without elements have the right class in an update. An update that changes `Order` there is refused instead of ignored. This needs a new store build.
- **An array of a new or changed class no longer crashes the update.** If an update passed `arrayOf(Line(1))` with a new class `Line` as an `Array<out Shape>`, or added an entry to `enum class Mode` and some code kept its `Array<Mode>`, the app ended in a `ClassCastException` on the JVM and Android. Now it works, also if the array goes through an `Any`, a `Map<String, Any?>` or a generic class. This needs no new store build.
- An update is refused with file and line if such an array cannot be what the installed app needs, for example a `Comparable[]` for `Mode.values().sort()` or `maxOf(a, b, c, d)` with entries of an enum. Before, it crashed. The same goes for `x as? Array<Mode>`, which took any array for an `Array<Mode>`. [What to write instead](README.md#known-limits)
- An entry of an enum that an update changes or adds is also refused where it went unnoticed before and crashed: in `f(*Mode.values())` for a `vararg x: Enum<*>`, in a second constructor, as an argument of an entry of another enum, in a reference such as `Mode.A::title`, and in `all[0] = Mode.A`.
- **A call without values for a generic `vararg` no longer crashes the update.** For `fun <T : Shape> total(first: T, vararg more: T)`, a changed function that called `total(Square(3))`, or `total(x, x)` with an `x` of its own type parameter, ended in a `ClassCastException` on the JVM and Android. This needs no new store build. An update is refused with file and line if it passes values of its own type parameter to a function of the app whose `T` has an interface before a class in its bounds, or a bound of a library that the app uses nowhere else.
- **An update notices if only the type of such a call changes,** as from `many<Int>()` to `many<String>()` for `fun <T> many(vararg all: T)`. Before, it did nothing, without a word. This needs a new store build.

### What an update can contain

- **Apps with annotated objects can be updated again.** If the app had an object such as `object : Bridge { @JavascriptInterface override fun load() … }` in a function, 0.1.0-beta.10 refused every update, also one that did not change it. Now an update is refused only if its own code would make such an object. This needs no new store build.
- An update is also refused if such an object comes from an inline function, a default value, a class that is new or replaced, or a function that the update needs because of a class of another module. Before, the object lost its annotations without a message.
- An update can call `super` of an interface, such as `super.reversed()` of a `Comparator`, for an object whose class adds another interface. Before, the app crashed with a `ClassCastException`. This needs a new store build.
- An update can create objects of a class that names an interface and also one below it, and calls `super` of the first one. Before, the app crashed with a `VerifyError`. This needs a new store build.
- `getOrDefault` and `remove(key, value)` work for a class of an update that implements an interface of the app below `Map<String, Int>`. Before, the app crashed with a `NoSuchMethodError`. This needs a new store build.
- An update is refused if one of its classes implements an interface of a Java library that only its package can see. Before, the app crashed with an `IllegalAccessError`, sometimes also at an object of another class. This needs a new store build.
- An update can contain a function that suspends and later has a branch with `error("…")` or another call that never returns, such as `val x = text ?: error("no text")`. Before, some of them were refused with "uses an argument after the call". This needs no new store build.
- The report of an update has a note with file and line if it adds or changes a class that is `java.io.Serializable`, because Java serialization of it throws a `NotSerializableException`, and where code asks for the Java class of an object that can be of a class in the update. Before, the build said nothing. This needs no new store build.

### Controls

- **The status icons of a phone are readable on the bar of the controls,** also if the app has another theme than the system. A light app in a dark system had black icons on the dark bar. The icons follow `darkTheme` like the bar, on Android and iOS, and return to the app in landscape. Apps have nothing to change ([ADR 0025](docs/decisions/0025-status-icons-follow-the-bar.md)).

## 0.1.0-beta.10 (2026-12-31)

**The API for the first store release.** An app in the store keeps what it was built with, so this changes nearly every name once. Ship a new store build and record its release: the runtime, plugin and CLI have to be of the same version as always.

- **Two keys instead of one.** `overdub keygen` makes a key for every day and a backup key for the safe. An update of the backup key ends the first one on every device that takes it, also if a thief has signed the highest number there is. See [the two keys](README.md#the-two-keys) and [ADR 0023](docs/decisions/0023-trusted-keys-in-order.md).
  *Migration:* keep your `overdub.key`, make the second one with `overdub keygen --one overdub.backup.key`, and set `publicKeys = listOf("<the key you have>", "<the new one>")`. Releases that are out already trust only the old key.
- **Keys and server are in the build file,** `overdub { publicKeys = listOf(…); server = "https://…" }`. The build checks the keys, `overdub release` keeps them in `overdub/<release>/keys`, and `publish` and `withdraw` refuse a key that the release does not trust. `publish` with a backup key needs `--retire-earlier-keys`, also for a preview. `withdraw` with it ends the first key also if there was no update yet. A `server` that is not `https` stops the build.
- **`OverdubApp.start(directory)` and `OverdubApp.UpdateEffect()` are all that most apps need.** `start` has other parameters: `(directory, publicKeys, server, groups, checkNow, onEvent)`. Without keys, or in a build without Overdub, it does nothing. Put `UpdateEffect()` at the beginning of the UI. It now also notices a UI that hangs while it is drawn.
- **No `withUi` any more.** On Android and iOS, a start for a push message or a background task leaves nothing behind if it comes through the start and shows no UI. A crash or a hang during the start still counts.
  *Migration:* remove the argument.
- **Checks have a result.** `Updates.check()` is a suspend function and returns an `UpdateEvent` with a `kind`, a `message` and the number of the `update`. The same events go to `onEvent`, and are printed by default. The last one of a check is its result. A `when` over the kinds needs an `else`, as later versions can have more of them. Two checks at the same time share one answer.
- **After the first confirmation of an update the app checks once more by itself,** so a deployment server sees at once that it works.
- **An app asks only over `https`,** except on this computer, and takes at most 64 MB. `publish` refuses larger updates. On Android, the release build needs the permission `INTERNET`, and the event of a check says so if it is missing. 403 from object storage such as S3 means that there is no file.
- On iOS, updates are no longer part of the backup. On Android pass `noBackupFilesDir`.
- An iPhone that was locked at the start can still get updates later in the same process.
- `overdub-runtime` is an `api` dependency of the module with the plugin. *Migration:* you can remove it from `androidApp`.
- Internals need an opt-in: `Overdub`, `Module`, `SignedUpdate` and all else that is not in the table. `Updates.accept` takes an update that you have fetched yourself, with all checks. The deployment server refuses updates that were signed by a computer whose clock is more than a day ahead.
- Removed: `universal` in the build file and `-Poverdub.universal` (use `embedInventory`), and `publish --universal` (use `--preview`).

The calls were the same in beta.7, beta.8 and beta.9, so this is for all of them:

| Before | Now |
| --- | --- |
| `OverdubApp.start(directory, key, server, withUi)` | `OverdubApp.start(directory)`, with keys and server in the build file |
| `Updates.start(directory, key, OverdubApp, withUi = false)` | `OverdubApp.start(directory)`, or `OverdubApp.start(directory, listOf(key, backupKey), server)` |
| `Updates.opened()`, five seconds, `Updates.worked()` | `OverdubApp.UpdateEffect()`, or `Updates.uiStarted()` and `Updates.confirm()` |
| `Updates.download(server)` | `Updates.check()`, with the server of the start |
| `Updates.download(server)` is `true` | `Updates.check().kind == UpdateEvent.Kind.READY` |
| `Updates.problem` | the result of `check()`, and `onEvent` |
| `Updates.accept(bytes)` is `true` | `Updates.accept(bytes).kind == UpdateEvent.Kind.READY` |
| `Overdub.open` with an update that you fetched yourself | `Updates.accept(bytes)` |
| `Overdub.active?.label` | `Updates.running`, the number that `overdub publish` shows. The label was only the release, the same for all of its updates. |
| `Overdub.describeFailure(exception)` | `Updates.describeCrash(exception)`, for [crash reports](README.md#start-the-updates) |

*If your app reports problems to Sentry and fetches by itself*, the prefix of a text decided what to report. Now the kind does. The thread, the second download after `worked()` and the check for an empty key or `hostId` are no longer needed:

```kotlin
// before
Updates.start(directory, publicKey, OverdubApp, withUi = false)
telemetry.tag(UPDATE, Overdub.active?.label)
Updates.problem?.let { report(UpdateProblemException(it)) }
thread(isDaemon = true) {
    runCatching { Updates.download(server) }.onFailure(::report)
    Updates.problem?.takeIf { it.startsWith("refused an update") }?.let { report(UpdateProblemException(it)) }
}

// now
val worthAReport = setOf(Kind.REFUSED, Kind.WENT_BACK, Kind.STORAGE, Kind.WARNING)
OverdubApp.start(directory) { // keys and server are in the build file
    if (it.kind in worthAReport) report(UpdateProblemException(it.message))
}
telemetry.tag(UPDATE, Updates.running?.toString())
```

Keys that you pass to `start` take the place of those in the build file. So pass none, or all of them: with only the old one, the app does not trust the backup key, and `overdub publish` cannot notice that.

If telemetry starts after the updates, as in the iOS app, collect the events until then: `val events = Channel<UpdateEvent>(Channel.UNLIMITED)`, `onEvent = { events.trySend(it) }`, and read them in the coroutine that reports. In the UI, `OverdubApp.UpdateEffect()` takes the place of `confirmStartup()`.

*If your app chooses between origins and shows a status*, pass the directory, all keys and the server of the origin to the start. "Failed" and "up to date" can no longer be mixed up:

```kotlin
// before
Updates.start(source.directory, source.publicKey, OverdubApp, withUi = false)
when {
    Updates.download(server) -> Status.RestartRequired
    Updates.problem != null -> Status.Failed
    else -> Status.UpToDate
}

// now
OverdubApp.start(source.directory, source.publicKeys, source.server, checkNow = false)
when (Updates.check().kind) {
    Kind.READY -> Status.RestartRequired
    Kind.UP_TO_DATE -> Status.UpToDate
    else -> Status.Failed
}
```

`Tracks.updates(OverdubApp)` has `publicKeys` in place of `publicKey`. With `checkNow = false` the app asks only when you do: at the start, on every resume and after `confirm()`. In `onResume`, `Updates.uiStarted()` takes the place of `opened()`. For snapshots of live previews, which use `Overdub.install` and `Overdub.active`, add `@OptIn(OverdubInternalApi::class)`.

**Also:**

- **An update gets the code of the right target if another module has several**, such as Android, iOS and a JVM target. Before, Overdub took the files of any of them: the update was refused because "the release has no files of the module", or it contained the code of the wrong target without a word. A release that was kept with the wrong files needs a new store build. A module without Overdub that uses the Compose plugin and has several iOS or macOS targets no longer stops the build with "several available matching variants".
- `overdub update` warns with file and line if an update changes only one of two functions with the same reference, such as `bus.add(this::onEvent)` and `bus.remove(this::onEvent)`. [The two are not equal](README.md#known-limits), so the listener would stay registered.
- Two references to the same function that an update creates, such as `bus.add(this::onEvent)` and `bus.remove(this::onEvent)`, are equal, also as `Listener(this::onEvent)` for a `fun interface`. Before, a listener could stay registered without a word. This needs a new store build. A reference in code that the update does not change is [still another one](README.md#known-limits).
- **An update reads the fields that a class inherits from a Java class**, such as `count` of a `ByteArrayOutputStream` or `x` of a `Point`. If the update replaced the class or added it, they were 0 or `null` before, without a word. This needs a new store build.
- An update can replace a class that extends a collection, such as `class Modes : ArrayList<Mode>()` or one with `AbstractMutableList`. Before, the app crashed with a `ClassFormatError` or "abstract method not implemented" as soon as it made such an object. This needs a new store build.
- **An update can override the protected members of a Java class**, such as `initialValue` of a `ThreadLocal` or `removeEldestEntry` of a `LinkedHashMap`. Before, the app went on with the old one without a word. If a class of an update overrides a member that native code cannot reach there, such as `toArray` of an `ArrayList`, the build now refuses it with the name of the member. This needs a new store build.
- With several modules, `super.next(…)` and protected members work in a class of an update if another module extends the same library class with another constructor. Before, the app crashed with a `ClassCastException`. This needs a new store build.
- `super.toString()` in an exception of an update has the text of the exception and not `Err@1f2e3d`. This needs a new store build.
- An update no longer crashes with a `ClassFormatError`, `VerifyError` or `StackOverflowError` if it makes an object below an interface such as `interface Tags : Iterable<String>`, below `Hashtable` or `AbstractMutableMap`, or below an exception of the app that is replaced as well. This needs a new store build.
- An update can add an interface to a class whose code for it is in a Java class, such as `interface Sized { fun size(): Int }` to a `ByteArrayOutputStream`. Before, the call crashed with "no method".
- An update can call an override that leaves out a default value of the base class which uses another parameter, such as `open fun name(first: String, second: String = first)`. Before, the update was refused with "unresolved captured value".
- If a folder or the plugin itself cannot be read for a moment, the build now ends with that error. Before, Overdub went on as if it were empty, so an update could be refused because of "another toolchain", and a store build could keep the hash of nothing. `overdub release` refuses such a build.
- `overdub update` compares the Xcode project and the Android app with the commit of the store build, which `overdubRelease` now keeps in `<target>.commit`. It also names the `project.yml` of XcodeGen. `--store-file` adds files of your app, and `--fail-on-store-files` ends with an error if one of them has changed. An older command line tool cannot download a release that was uploaded with this file, so update it on every computer.
- An update for iOS works if a module of the app also has a JVM or Android target. Before, the update build took the files of the wrong target and said "the release has no files of the module", so that the change needed a store release.
- The store build is smaller: the code of a constructor with many parameters, such as that of a data class, grows with the number of its fields, no longer with their square. Updates can also change the start values of a data class with 100 properties and more. This needs a new store build.
- An update can turn a lambda into a `fun interface` or a Java interface such as `Comparator` if the app does the same with a function reference, as in `Comparator(::compare)`. Before, it crashed with a `ClassCastException`. This needs a new store build.
- **Android: an update is refused if a resource, an asset, a native library, a rule for R8 or a manifest has changed, whatever folder it is in.** Before, Overdub only looked into `src/androidMain`. A changed string in `src/main/res` or in generated resources gave an update without it, and nobody said so.
- The build fails if the plugin is in a module that Overdub cannot update, such as one with `com.android.library`, `com.android.application` or `kotlin("jvm")`. If a `subprojects { … }` applies it to all modules, leave these out. Before, nothing happened there, and the app never got an update.
- An included build can use the plugin, too. Before, every update of the app was refused, because "project ':lib' has other code".
- `overdub { keep = … }` works in the store build: what it names has no check for updates, and an update that changes, replaces or adds it is refused. Before, it only had an effect on full updates.
- After an update has replaced a class, for example an enum with a new entry, unchanged code with a list of it works, such as `fun show(modes: List<Mode>) { for (mode in modes) … }`. Before, it crashed with a `ClassCastException`. The update now brings such code as well.
- An update can add or change an entry of an enum that implements an interface of the app. Before, it crashed with a `ClassCastException` as soon as code outside of the update used an entry through the interface. This needs a new store build. If the entries go where only a real enum works, such as `EnumMap`, a variable of the type `Enum<*>` or a check with `is Enum<*>`, the update is now refused, and `compareTo` returns how far two entries are apart, as in a native build.
- **A newer version of Overdub can update apps that are already in the store.** Before, the update build needed exactly the compiler plugin of the store build, so a mistake in it could not be fixed for these apps. `overdub update` now lets the plugin of the release say what has changed and writes the update with the current one ([ADR 0024](docs/decisions/0024-another-version-of-the-plugin.md)). This works for apps with the same format, from 6 on, and the same Kotlin version.
- **Updates have [format 6](docs/decisions/0020-format-6.md).** Apps built with an earlier version need a new store build before they can get updates from this one.
- Interpreted functions let go of objects that they do not need any more, like native code. A function that waited in `delay` or `collect`, or ran a long loop, kept everything it had ever used in memory.
- `@Volatile` works in classes that exist only in an update and on fields that an update adds. If an update adds or removes the annotation on a field of the app, that takes effect as well. Before, it was ignored without a word.
- A crash in an update names the file and the line: `in shop/total (Cart.kt:12)`, in `Updates.describeCrash` and on the deployment server.
- A full update (`-Poverdub.full=true`) is refused if a start value or an init block of the app has an effect. The installed app still runs its own, so the effect came twice.
- An update that asks for the Java class of a class that exists only in it, such as `EnumMap(Size::class.java)` with a new entry in `Size`, is refused. Before, it crashed on the device.
- **Several processes of an app can use its updates,** such as `android:process=":push"` or a desktop app that is open twice. Before, a good update could be lost: a start in another process counted as a failed one, and an old process could write over what a newer one had stored.
- **iOS: the store build does not contain what asks the user for something unless your app calls it.** App Store Connect rejected apps that only use `AVAudioSession` to play sound, because Overdub also offered `requestRecordPermission` to updates (ITMS-90683). To offer such functions anyway, name the class or the function in `overdub { api.add(…) }`.
- **Serialization works whatever the order of the Gradle plugins.** If the plugin for kotlinx.serialization was applied after Overdub, updates got serializers without code and wrote empty objects. The build now fails if another compiler plugin writes code after Overdub, and names it. Parcelize and Metro also run before Overdub now.
- An update is right if a field of a class or an object gets a start value or loses it, such as `var id = next()` that becomes `var id: Int` with an `init` block. Before, the installed app kept the old constructor, and the build did not say so. In an object, `next()` still ran, and an update that was installed into a running app could end it.
- A class with very many fields, such as a data class with 250 properties, no longer ends the store build with "Method too large".
- `overdub update` names the files of the Xcode project and of the module of the Android app that changed since the release. No update can contain them, and Overdub does not compare them. Before, it only said "nothing changed", for example after a change in `Info.plist`. In a CI job, `actions/checkout` needs `fetch-depth: 0` for this.
- **Hot reload keeps what `rememberSaveable` holds when it has to start the UI again**, for example after a new enum entry or a new property of a data class, and with every save after that. Enums and objects of your own classes start with their first value.
- `rememberHotReloader(host)` no longer takes `restart`. Put the UI into `HotReloader.Content { … }`. `HotReloader.show` returns whether the UI had to start again.
- **Hot reload also changes popups, dialogs and the rows of lazy lists, and they keep their state.** Before, they started anew. A function that was on the screen and in a row at the same time kept its old version in the row.
- A `@Serializable` class with an `init` block compiles in every order of the plugins. Before, Kotlin stopped with "Exception while generating code for internal constructor" if the app applied `plugin.serialization` after Overdub.
- The desktop hot reload controls also float next to a window of [Nucleus](docs/proposals/hot-reload.md#nucleus), instead of taking room inside the app. `OverdubDevFrame` finds it by itself, so there is nothing to add.
- **Hot reload survives a top-level value that throws.** With a typo such as `val port = "x".toInt()` the preview ended. Now the version before it goes on with its state, `OverdubDev` reports `REFUSED` with the reason, and the next save works.
- **An update that could be wrong without a word is refused in more cases, or right.** The build now notices all of these:
  - Two start values change places, and one reads the other through a function in a variable or a list.
  - An annotation that the app can read while it runs has changed, such as `@GET("songs")` of Retrofit. Reflection only sees the one of the installed app. The same holds for a function with such an annotation that goes away, and for a default value of an annotation class.
  - A library has the same version as in the store build, but other content, for example from `mavenLocal`. So far that worked only for some libraries on the JVM.
  - A changed image gets to an image library as an `Any`, for example through a `var`, a list, a function with `vararg` or another module.
  - Java code uses a `private` class of a Kotlin file.
- An `object`, a companion or an enum that exists only in an update fails like in a native build if its initializer throws: with an `Error` that has the exception as its cause, and it does not run again. Before, the app got the exception itself, and the initializer ran at every use.
- An update can go away while other threads run it. A call that had just begun could end in a `NullPointerException`. Other threads now also see an object of an update with everything that its initializer has set.
- Hot reload keeps the state of the screen when you edit a constant top-level `val`, such as `val title = "Shop"`, again and again. Before, the whole UI started anew with the second edit.
- Hot reload shows a change in a function whose result is remembered, as in `remember { title() }`, also through other functions, interfaces and modules. The same goes for rows of a list, drawings and `derivedStateOf`. Only that value is made again, so counters and open pages stay, also when you undo the edit. Before, the old value stayed on the screen. See the [limits](docs/proposals/hot-reload.md#limits). Real updates do not change.
- Hot reload shows an edit in a composable function that returns a remembered value, such as `fun rememberTitle() = remember { "Shop" }`. Before, the old value stayed on the screen, and another number of `remember` calls in it crashed the UI and brought back the version before.
- After something killed `overdub dev`, its Gradle kept building every save. The next `overdub dev` or `overdub share --live` in that checkout now [ends it first](docs/proposals/hot-reload.md#how-it-works).
- If a hot reload build fails because of the code, the controls show the errors of the compiler with file and line. `overdub share --live` does not send them. Update both `overdub` and the app.
- On Windows a save now and then did not show in hot reload, because `:overdubCompareDesktop` failed with an `InvocationTargetException`. Windows does not replace the update in the moment when `overdub dev` looks for a new one, so Gradle now tries again for up to five seconds. If the comparison fails for another reason, the message now names it.
- `overdub dev` says what really became of a save. Before, it said "on the screen" also if the app had refused the change or crashed with it. Now it gives the reason or names the functions that crashed, and [`overdub agent events`](docs/agent-tools.md#inspect-a-process) has the same for apps without pairing. Update both `overdub` and the app.
- `overdub dev` and the controls in the app name [what a change does not do in a running app](docs/proposals/hot-reload.md#what-a-running-app-does-not-show): code that only runs at the start, start values that stay, existing view models and remembered objects, and new routes of a `NavHost`. Before, it said only "on the screen". Update `overdub`, the Gradle plugin and the app.
- `OverdubDevFrame(OverdubApp, connectAtStart = true)` connects to the build computer when the app starts, so nobody has to tap **Use the build computer** every time. It is off by default. See [In-app controls](docs/proposals/hot-reload.md#in-app-controls).
- GitHub Releases and GHCR carry the CLI and Maven repository. Only stable versions will go to Maven Central. [Get beta.10](README.md#use-it-in-an-app) from GitHub Releases or `ghcr.io/bierdav/overdub:0.1.0-beta.10`. The server image is tagged `ghcr.io/bierdav/overdub-server:0.1.0-beta.10`.

## 0.1.0-beta.9 (2026-12-30)

- Configure the deployment server with an explicit `OAUTH_ISSUER` for OpenID Connect and `GITEA_URL` for linked Gitea accounts. The hosted provider preset has been removed.
- The dev frame adapts to dark mode, shows an upright label and bottom-up progress on the left in landscape, floats as an icon to the left of JVM desktop windows and opens a D-pad panel on Android TV. TV players can use `DevTvMode.InApp` with `LocalOpenOverdubControls` to keep playback controls and video clear. Use `Hidden` for picture-in-picture. On the desktop the icon widens to the status when you point at it, and a click opens the controls in the same bubble. The app stays visible.
- [In-app hot reload controls](docs/proposals/hot-reload.md#in-app-controls) for Compose development builds. Wrap your app in `OverdubDevFrame(OverdubApp) { App() }` from `overdub-dev-ui` to review links, switch servers, hold an edit and return to the installed app. The bar uses recent build times, Gradle milestones and download progress to fill as you save. The monochrome logo morphs between states. When returning to Live, the tile cuts its own notch and the upper-right gap stays open. Each attempt fills to the edge before fading and short ticks show when the app is reconnecting. Choose the build computer with one tap. Android keeps the selection on rotation, and desktop remembers approved servers across checkout rebuilds. The existing `OverdubDev` API still works without the UI.
- On the JVM, `overdub dev` builds the first comparison while Kotlin compiles the classes and reuses it for body edits that preserve the types callers see. A failed incremental Kotlin compile with a known compiler diagnostic gets one full retry of that module. Local JVM previews start serving changes after the first successful Gradle build, even if a repair reuses the previous update. See [hot reload](docs/decisions/0008-hot-reload-sends-updates.md) for the limits and the full comparison switch.
- The Gradle plugin selects the matching compiler plugin for [Kotlin 2.4.21 and 2.5.0](docs/kotlin-versions.md). Keep the original compiler version for updates to each release.
- The JVM and Android builds share the check for null arguments in generated calls. The [counter APK](docs/binary-size.md) saves 48 KiB without dropping entry points. A null where a value was required still throws, but the message no longer names the type.
- The [interpreter](docs/android-interpreter.md) handles the end of common inclusive range loops in one step. The update format stays the same.
- [Refused updates](docs/diagnostics.md) now point to the helper that failed when its source is available, show the calls that led there and suggest how to change the code or the next store build.
- [`overdub init`](docs/setup.md) adds the plugin and release to the app's Gradle Kotlin script and checks the result. `overdub doctor` shows Kotlin modules, targets and versions, and says whether a release has been recorded.

## 0.1.0-beta.8 (2026-12-29)

- **[`overdub share`](docs/tracks.md#share-a-checkout) goes from a checkout to a link in one command.** It builds the app, uploads it and prints the link. Server and variant come from `overdubApk`, the title and the number from the pull request. The build leaves out R8 and lint by itself. `overdub share --live` shows every saved change in the installed app instead, also in a new checkout: `overdub publish-apk --release` gives the server the files that this needs. Update the server first.
- **Hot reload survives a change that crashes the UI.** The version before it comes back, also if the crash comes later on another screen, and `OverdubDev` reports `REFUSED`. Before, the screen stayed as it was and ignored every tap, even after an edit that repaired it, or the whole app ended. `HotReloader.show` throws `CrashedChange` in this case.

## 0.1.0-beta.7 (2026-12-29)

- **[Tracks in the installed release app](docs/tracks.md#set-up-the-app).** With a `trackKey` in `overdubApk`, a release build switches between Main and the builds of branches and keeps its data. It asks before every switch, says when there is no way back because of a database migration, and opens links to tracks. `overdub dev --link` prints a link that shows a checkout in that app, and the app keeps the last five in its list. The dialogs are in English and German. `overdubApk` also has `buildTypes`, `migrations` and `dataVersions`. Apps that set the manifest placeholders themselves need five more, see the sample.
- **`overdub track publish` sends only the files that the server does not have** from the build before. For an APK of 108 MB that was 4 MB. The server keeps copies of the last APKs in its temporary folder, up to 200 MB. Apps with `overdubApk` also leave out the libraries for desktop computers that iroh brings along, about 12 MB.
- **Tokens open the keys for tracks, not a secret of the server.** Everybody who manages an app can run `overdub track setup` with a token of the app, and `overdub track token` makes one for each computer. The server can sign only while somebody uses such a token. `OVERDUB_SIGNING_SECRET` is gone: if you have used it with beta.6, run the setup again with `--replace`, publish Main with the new `trackKey`, and make new tokens.

## 0.1.0-beta.6 (2026-12-29)

- **[Tracks for branches](docs/tracks.md) on the deployment server.** `overdub track publish` uploads an unsigned release APK or an update of a branch and prints a link that works at once. The server signs it with keys of its own, never with the key of Main, and deletes it after the pull request is closed. Updates, APKs and channels no longer end each other. **Make a backup of the database before you upgrade the server:** beta.5 does not start with it afterwards. The app that switches between tracks follows.
- `overdub publish-apk` also takes release APKs with a `trackKey`. They all keep one `versionCode`, and the time of publication decides which one is newer. Their channel is `main` unless you name another.
- **Hot reload for an app that runs already.** In a checkout without a build, `overdub dev` compares with a release kept in `overdub/`. If several fit, the running app decides which one, and only that target is compiled. `overdub dev --release 1.4.0` picks one also next to a local build. See [Hot reload](README.md#preview-in-a-release-that-runs-already).
- `overdub dev` says why Gradle failed if the code was not the reason, for example because of a changed library.
- [Agent tools](docs/agent-tools.md) in `overdub dev --tools` let agents inspect paired development processes and drive parallel windowless Compose scenes. The JSON CLI reports build failures, installation and drawing separately.
- Hot reload refreshes top-level values computed by changed functions when the initializer is safe to repeat. Switching back to the base restores the original values even if the scene started with an update.

## 0.1.0-beta.5 (2026-12-27)

- **[Shizuku support now runs inside the development app](docs/android-apk.md#optional-shizuku-installer).** Set `shizuku = true` in `overdubApk`, remove `installerCertificate` and rebuild. The app asks for its own Shizuku grant. This also gives preview code elevated access. Only use trusted previews. You can uninstall the beta.4 companion once all your apps have migrated.
- **Verification gap.** Android 17 tests covered the signed download and fallback to Android confirmation. We simulated permission being granted while the app was paused. We have yet to verify an end-to-end upgrade with a live, authorized Shizuku service.

## 0.1.0-beta.4 (2026-12-27)

- [Android development APK updates](docs/android-apk.md) with `overdub publish-apk`, debug-only Gradle setup, optional Compose UI and a separately authorized Shizuku installer. Static sites, iroh and the deployment server can deliver signed upgrades. The installer archive is unsigned so each team can sign and pin its own copy.

- Three Mac jobs share the CI work and cache Kotlin/Native dependencies.

## 0.1.0-beta.3 (2026-12-27)

**Build and ship a new app and record its release before using beta.3.** Use the same version of the compiler plugin, CLI and runtime.

- In an app, `OverdubApp.start(directory, publicKey, server)` installs the stored update and checks for the next one in the background. In Compose, `OverdubApp.UpdateEffect()` confirms startup after five seconds. The manual `Updates` API still works.
- Run `overdub release` to keep the manifests, then `overdub update` and `overdub publish --key overdub.key --to public/`. Publishing without file arguments checks that the files belong to the last successful update. Use `--preview` for a signed static preview. The older `--universal` spelling still works.
- In the Gradle DSL use `embedInventory` in place of `universal` (still accepted). Move `mode` and `full` to `-Poverdub.mode=…` and `-Poverdub.full=true`. Remove `releases` and move any custom release directory to `overdub/` in the app module so the CLI and server can find it.
- Interpreter frames, closures and platform helpers are internal. Calls emitted by the compiler are marked with `OverdubCompilerApi`. Both linkers share one writer for the common binary records.
- DotKt implements the new HTTP and inventory digest interfaces. Its download checks can revalidate an exact update.
- CI runs compiler, conformance and Gradle plugin tests in parallel groups. The [local commands](docs/testing.md#running-a-ci-job-locally) still run the full suites for your platform.

- **Universal OTA compilation is the default for regular Gradle updates.** Rebuild the app for the new manifest and OVU2 archive. `overdub update` shares compilation across compatible builds, keeps the portable archive and produces a compact file per release for static hosting or rollouts. `overdub dev` links on demand for known builds. Other compatible dev builds link locally. `embedInventory` controls inventory embedding. Use `publish --preview` for static previews and `inventory` to add a later build. Updates and any UI remain optional.

- Experimental [DotKt support](modules/dotkt/README.md) for .NET 10 includes MSBuild integration, signed updates and optional JIT compilation of integer arithmetic.

## 0.1.0-beta.2 (2026-12-25)

The first version on Maven Central, for trying Overdub out. 0.1.0-beta.1 was never published.

### Added

- **Hot reload finds your computer by itself:** over a cable, in the same Wi-Fi and from any other network, through [iroh](https://www.iroh.computer). It goes on when you unplug the phone and when you plug it in again. No `adb reverse`, no address and no `--lan` any more. Only the computer that built the app can send it updates, and all connections are encrypted. See [ADR 0013](docs/decisions/0013-hot-reload-over-iroh.md).
- **Use Overdub without a checkout:** the plugin and the libraries are on Maven Central, and every GitHub release has them as a Maven repository in a ZIP file, next to the command line tool.
- **Updates of apps with several modules:** apply the plugin to every module that updates should be able to change. One update contains the changes of all of them, also where they use each other. Hot reload and `-Poverdub.mode=force` do the same.
- **Images, fonts and files in updates:** an update brings the new and changed files of Compose resources, not only texts, and native code shows them as well. Going back shows the old ones again. Hot reload shows a changed image, too. In an app with several modules, every module with the plugin can have such files, and code in the others shows them as well. What an update cannot do right is refused with the name of the file, for example `Res.getUri` of a changed file. See [what we tried on Android and iOS](docs/testing.md#images-and-fonts).
- **An optional deployment server** in [`server`](server/README.md): gives an update to more and more devices, pauses by itself if it crashes or a signal of the app gets worse, takes it back, and shows all of it on the web and on the desktop. It sends a message to Slack, Mattermost, Discord, Matrix or your own program when a rollout has paused by itself or waits for approval. Whoever can push to the repository manages the app.
- `overdub publish --server` sends one rollout for all builds. It takes several updates now, also with `--to`.
- `Updates.download` returns whether an update waits for the next start, and can name `groups`. `Updates.signal` counts what matters to you. Both are only sent to a server that asks for them.
- Crash reports name the interpreted functions, and leave out messages.
- **Updates that do not work go away by themselves:** `Updates` downloads and stores updates in the app, and goes back to the last one that worked if one crashes or hangs.
- **Old updates cannot be offered again:** every signed update has a number that grows.
- **`overdub update`** builds the updates for every release that you keep and every target that the computer can build, and says which of them need a store release and why. `overdub publish` takes all of them as one rollout.
- **A check for pull requests:** `uses: BierDav/overdub/check@v0.1.0-beta.2` in GitHub Actions, or `overdub update --check`, says whether a change can go out as an update.
- `./gradlew overdubUpdate` builds the updates of one release for all targets, and `-Poverdub.release=1.3.0` goes before `release` in the build file.
- **Benchmarks** for updates, hot reload and the interpreter in `benchmarks`, with [the results](docs/benchmarks.md).
- `overdub dev` says how long the app took to show a change.
- **`overdub`, a command line tool:** makes keys, signs and publishes updates, takes them back, shows what is in them.
- **Hot reload:** `overdub dev` and `OverdubDev { … }` from the new module `overdub-dev` show saved changes in the running app. Tried on the desktop, on an Android phone and on an iPhone, there also with native views and bars.
- **Signatures:** `Overdub.open(bytes, publicKey, host)` accepts only updates signed with your key.
- **`./gradlew overdubRelease`** keeps the manifest of the build that goes to the store, and refuses to replace it with another one.
- `overdubUpdate<Target>` builds an update. The name follows the same pattern for every target, unlike the compile tasks.
- A sample app in `samples/counter`. `./gradlew iosApp` packs it for an iPhone.
- Kotlin's own compiler tests run natively and interpreted.

### Changed

- `overdub dev` needs Java 21, and so does hot reload on the desktop. `--port` and `--lan` are gone, and `OverdubDev` takes the public key of the computer instead of an address. The Gradle plugin puts it into the app, so leave the parameter out. Build and install the app again.
- Set `overdub { release = … }` in the module that starts the app. A module without it is a part of the app, and `project.version` no longer counts as the release.
- Updates have another format, and the manifest of a store build lists the files of Compose. Make a new store build before you update resources.
- `overdub withdraw` says so if the published update has another format than it writes. The apps would refuse it and keep their update.
- If a change cannot be an update, `overdubUpdate<Target>` fails and not the compile task before it. The reasons are in `refused.txt`. With other libraries the code is compiled first, so a mistake in it is found as well.
- `overdub withdraw` needs `--key`. It publishes a signed update without content instead of an empty file `latest`.
- Signed updates have another format. Publish updates again that you signed with an older version.
- `overdub-gradle` is now `overdub-gradle-plugin`. The plugin ID stays the same.
- The modules are in `modules`, and their folders have no prefix any more: `overdub-cli` is in `modules/cli`. Artifacts and Gradle projects keep their names.
- Hot reload is faster, for a small app about twice as fast: Gradle waits less for further changes, and nothing is generated that nobody uses.
- An update for iOS can call everything that the UIKit classes of the app have, also functions of the class itself such as `UIColor.redColor` and those of its super classes.
- Hot reload makes a native view again if the `factory` of its `UIKitView` or `AndroidView` changes.
- `Overdub.parse(bytes, offset, host)` is now `Overdub.parse(bytes, host)`.
- The list in `surface/` is gone. Every store build offers whole library packages, and `overdub { api.add("package") }` adds more.
- `manifests` is now `releases`. A normal build no longer writes into your source folder.
- Updates are in `build/overdub/patch/<target>/update.ovd` instead of `build/overdub/<target>/patch.bin`.
- The ID of a build covers its whole content. Before, two different builds could have the same one.

### Fixed

- Hot reload could crash when you changed `Counter("a")` to `Counter(word())` or the other way around. The calling function now starts anew when the change affects how Compose compares arguments.
- **If Java code in your module used a constant, a changed value was lost there without a word.** Java copies it, and an update cannot change Java code. Such an update is refused now. The same goes for `@JvmOverloads` with another default value.
- **An update could change the wrong private function or property** if two files in the same package have the same name, such as `Platform.kt` in `commonMain` and in `iosMain`, and both have one with this name.
- On the desktop, an app with the same class in two of its modules could crash with an update that uses the class. If the class itself changes, the update is refused, because the app can only use one of the two.
- **Java code kept calling the old code without a word** if a function with `@JvmOverloads` got another parameter, or if another change made its call mean another function. Such an update is refused now.
- A module without the Compose plugin of Kotlin offered no functions of libraries to updates.
- **Two builds that differ only in a default value could have the same ID,** so an app could take the update of the other one. The ID covers everything now that the build writes down about the app.
- **If a line like `var count = 12` moved behind an `init` block that uses it, or the other way round, the update kept the old order without a word.** Now it replaces the whole object. For code outside of classes it is refused. If nothing uses the value in between, such lines can still move, and new ones can come.
- An object that an update replaces was `null` for other code that uses it while it starts.
- If `abstract fun make(): Any` became `: Word`, an update crashed with a class that already had `override fun make(): Word`.
- An update could take a function of your own for one of Kotlin if it was in another module and had the same name, such as `forEach`, `arrayOf` or `typeOf`.
- A module with the plugin but without kotlinx-coroutines could not be compiled.
- **A changed or removed file in `files/` was lost without a word:** the update build succeeded, and the app went on to read its old file.
- Hot reload did not show a changed text if the function that shows it had not changed.
- The deployment server lists all of your repositories and finds releases in those of every account. `/health` answers with 503 without the database, and the admin token also signs in on the web if there is a provider. Updates go out without gzip, and to as many devices at once as the memory allows: a slow download takes 1.8 MB, and the others ask again later.
- Hot reload showed no change inside the content of another function if that content uses nothing from around it, as in `Card { Text("Hello") }`. It also kept a lambda, such as a click handler, if only a local value, function or class had changed that the lambda uses.
- **Two releases that differ only in a library or another module had the same ID,** so an app could take the update of the other one. The ID of a build covers its libraries now.
- **Changes in Java sources and resources were lost without a word:** the update is refused now and names the file. On Android this includes `res`, `assets`, `jniLibs` and the manifest of the module.
- **An app for iOS or macOS with several modules could only get updates from the folder where its release was built:** Kotlin writes the paths of the source into the other modules, and they counted as a change. The folder name of an included build counted, too.
- On Android, changed resources, assets, native libraries and manifests of other modules were lost without a word. The same went for their `composeResources` on iOS and macOS.
- On the JVM and Android, an update was built from code with a mistake that Kotlin only finds at the end, such as two functions with the same signature for Java.
- `Updates.problem` is null again as soon as the server answers. It also says when an answer is no update, such as the login page of a hotel. Such a page no longer counts as a receipt, so a crash report is not lost to it.
- **Changes in other modules were lost without a word:** an update contains only modules with the plugin, but the build succeeded when another one had changed as well. It is refused now and names the module, also if your app uses it only through another module. The same goes for the versions of their libraries.
- An Android app that consists of several modules could not be built with Overdub: Gradle did not know in which form to compare them.
- An iOS app with a native view of its own, such as `class Dot : UIView(…)`, could not be built with Overdub.
- The sample did not start on iOS 27, which requires apps to use scenes.
- About a dozen differences between interpreted and native code, found by Kotlin's tests. Among them: suspend functions that return a value class or `Nothing`, `fun interface` with a value class, empty `vararg` of unsigned numbers, nested arrays, and methods that appeared twice in a generated class.
- A normal build no longer prints a warning, so projects with `allWarningsAsErrors` can use Overdub.
- An iOS app that implements a delegate, such as `UIApplicationDelegateProtocol`, linked classes that it never uses. With one of a newer iOS it would not start on an older one.
- Damaged update files are refused with a message instead of a crash.
- Compiling several targets at the same time in one Gradle daemon could mix them up.
