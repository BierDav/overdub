# Changelog

Nothing is released yet. Until 1.0 every version can break the format of updates and manifests: build the app and its updates with the same version of Overdub.

## Unreleased

### Added

- **`overdub`, a command line tool:** makes keys, signs and publishes updates, takes them back, shows what is in them.
- **Hot reload:** `overdub dev` and `OverdubDev { … }` from the new module `overdub-dev` show saved changes in the running app. Tried on the desktop and once on an Android phone, not yet on iOS.
- **Signatures:** `Overdub.open(bytes, publicKey, host)` accepts only updates signed with your key.
- **`./gradlew overdubRelease`** keeps the manifest of the build that goes to the store, and refuses to replace it with another one.
- `overdubUpdate<Target>` builds an update. The name follows the same pattern for every target, unlike the compile tasks.
- A sample app in `samples/counter`.
- Kotlin's own compiler tests run natively and interpreted.

### Changed

- `overdub-gradle` is now `overdub-gradle-plugin`. The plugin ID stays the same.
- `Overdub.parse(bytes, offset, host)` is now `Overdub.parse(bytes, host)`.
- The list in `surface/` is gone. Every store build offers whole library packages, and `overdub { api.add("package") }` adds more.
- `manifests` is now `releases`. A normal build no longer writes into your source folder.
- Updates are in `build/overdub/patch/<target>/update.ovd` instead of `build/overdub/<target>/patch.bin`.
- The ID of a build covers its whole content. Before, two different builds could have the same one.

### Fixed

- About a dozen differences between interpreted and native code, found by Kotlin's tests. Among them: suspend functions that return a value class or `Nothing`, `fun interface` with a value class, empty `vararg` of unsigned numbers, nested arrays, and methods that appeared twice in a generated class.
- A normal build no longer prints a warning, so projects with `allWarningsAsErrors` can use Overdub.
- An iOS app that implements a delegate, such as `UIApplicationDelegateProtocol`, linked classes that it never uses. With one of a newer iOS it would not start on an older one.
- Damaged update files are refused with a message instead of a crash.
- Compiling several targets at the same time in one Gradle daemon could mix them up.
