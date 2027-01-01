# When Overdub refuses an update

Run `overdub update --check` from the project root. Find the release and target marked
**needs a store release**. The code compiled, but the installed app cannot run the change
as written. The check can pass with this result. A Kotlin or Gradle error fails the check.

The terminal and the pull request summary show up to five reasons per target. The app
module keeps the full list in `build/overdub/updates/<release>/<target>.txt`. Each line
describes one problem. After an edit, run the check again against the same release.

## A new library call

A screen calls `price()`, which uses a new helper in `Money.kt`. The app in the store
has no entry point for `Currency.getInstance`. The JVM compiler reports this line.

```text
Money.kt:2: result -> price -> sample/currency():java.util.Currency?: native API not in this app build: call:java.util.Currency.getInstance(kotlin.String?):java.util.Currency?. Use an API already in this release or try overdub { api.add("java.util/Currency") } in the next store build
```

Open `Money.kt` at line 2. That is the declaration of `currency`. The arrows show how
the compiler reached it from the changed function. A long path skips the middle with
`…`. For code compiled in another module, the compiler may only know the module name
and the location of the changed function that led to the helper.

For this release, use a call the app already offers. If the screen just needs to show
the currency code, it can display `"EUR"` directly. To make the library available to
future updates, put this in the module's `build.gradle.kts` before the next store build.

```kotlin
overdub { api.add("java.util/Currency") }
```

This changes what the new app offers. Devices on the earlier release still need the
original workaround. Some calls need a particular set of type arguments or omitted
arguments. When the compiler asks for the exact call, include that call in the next
store build. See [how Overdub selects library APIs](decisions/0003-packages-instead-of-a-function-list.md).

## An inline function in another module

The `core` module supplies `inline fun <reified T> matches(x: Any) = x is T`.
Changing its body to `x !is T` affects the copy in the caller.

```text
App.kt:6: sample/result():kotlin.String changed or uses something that changed, but cannot be translated: matches with a reified type is in another module and has changed. Keep matches in 'core' unchanged and edit the caller, or ship a new store build
```

For this update, restore the original body in `core` and change the condition in
`result` from `matches<String>("test")` to `!matches<String>("test")`. If every
caller should change, check them all or ship the change to `core` in a store build.

## Other reasons

| Message | What to do |
| --- | --- |
| `looks for the type in its <…>` | Keep the `TypeToken` or `TypeReference` in a function or `val` that does not change, or use `TypeToken.getParameterized`. An object of an update does not know this type. |
| `Android cannot keep it, and the app would crash` | Save something that the installed app knows: the name of an entry of an enum, or the values of an object one by one, with a `Saver` or `listSaver`. |
| `had the type`, `got or lost @Transient` | Undo it or ship a new store build. Reflection and serialization go by the class of the installed app. |
| `is no longer @Synchronized` | Restore the annotation. The installed method still holds the lock while it runs the update. |
| `annotations that the app can read while it runs` | Reflection sees the annotations of the installed app. Restore them and keep them off new declarations. If nobody reads them, give the annotation class `@Retention(AnnotationRetention.BINARY)`. |
| `has other content` | A library has the same version as in the store build, but its file is another one, often from `mavenLocal`. Use the one of the store build. |
| `built with another toolchain` | Compare `App` and `now`. If only the version of Overdub and the plugin fingerprint differ, run `overdub update`: it [asks the plugin of the release what has changed](decisions/0024-another-version-of-the-plugin.md). With another Kotlin version or format, restore the release's versions, including any local plugin changes. |
| `start value depends on when it is computed` | Use a function if the value should be read each time, or `by lazy` if it should be computed on first use. If it must run at startup, ship a store build. |
| `warning: … the reference to … is not equal to the one at` | The update is built. But if one place adds a listener and the other removes it, the listener stays. Change both functions in the same update, for example by moving the reference into a local variable in the unchanged one. If nothing depends on it, ignore the warning. |
