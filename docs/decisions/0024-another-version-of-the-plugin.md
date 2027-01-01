# ADR 0024: A fixed plugin can update apps that are already in the store

- **Status:** accepted
- **Date:** 2026-12-31

## Context

An update build compares the new source with the manifest of the release. The manifest has a hash for every function, made from the bytecode that the compiler plugin generates. Another version of the plugin can generate other bytecode for the same source, so its hashes say nothing about a change. That is why the update build refused every release of another plugin.

This was safe, but it had a price: a mistake in how the plugin translates code could never be fixed for an app in the store. Its updates had to be built with the old plugin, mistake included, until the users had a new app.

Whatever takes the place of that rule must never take changed code for unchanged. The app would silently keep the old code.

## Decision

**The plugin of the release says what has changed. The current plugin writes the update.**

The plugin of the release can describe the new source as well as the old one, with the same kind of hash. Since format 6 the manifest names its version, and every stable version stays on Maven Central. So `overdub update` builds three more times if the first try says that the release comes from another version:

1. A store build of the new source with the plugin and the runtime of the release. Nobody installs it, only its manifest counts.
2. The same with the current plugin.
3. The update. For each function whose hash in 1 is the one in the release, the source is unchanged, and its hash in 2 is what the current plugin would have written into the release. Every other function gets a hash that fits nothing, so it counts as changed.

`OtherPlugin.kt` puts this together to a manifest as if the current plugin had built the release. All checks after that are the ones that every update goes through.

**Both plugins have to describe the same things.** A hash may differ between 1 and 2. The names of functions, classes and fields, their order and what other modules see of them may not. If a new version names something in another way, the update is refused, and the message says what it is.

**The format stands for everything else.** The numbers of a release lead to entry points in the installed app. What such an entry point expects in which register is not in the manifest. If a new version changes that, or an instruction, or how code from the update is called, it has to raise `Op.FORMAT`. Releases with another format or another Kotlin version are refused as before.

**Such an update is for one build.** A universal update is compared on the device with hashes that the plugin of that app wrote, so it needs the same plugin.

### What we did not do

- **A hash of the source instead of the bytecode.** It would have to contain everything that the bytecode depends on: inlined functions, constants, default values and overloads of other modules, what Compose adds. One thing forgotten is changed code that nobody notices. The comparison above uses the hash that every update has relied on so far.
- **A list of plugin versions that are known to be compatible.** Somebody has to be right about it for every function of every app.
- **Leaving the check out if only the version differs.** That is the mistake that the check is there for.

## Consequences

- **The current plugin has to work with the runtime of the release**, because it describes the source as if it had built that app. The code that it writes into a store build may only call functions that this runtime has. A new one needs a new `Op.FORMAT`, or the plugin has to do without it if it is not there. The same goes for the options that the Gradle plugin passes to the compiler plugin: Kotlin stops at one that the plugin of the release does not know.
- The source that the Gradle plugin generates for the app, such as `startUpdates`, is compared like the code of the app. Whoever changes it puts it into every update of such a release.
- `overdub-compiler` and `overdub-compiler-kotlin24` always have to stand for the same Kotlin versions. A new Kotlin version gets an artifact with a new name.
- Beta versions are not on Maven Central. An app that was built with one needs its Maven repository, the ZIP of that release, for its updates.
- An update for such a release takes about four times as long. `overdub update` does it without being asked. A plain `./gradlew overdubUpdate` refuses and names the command. If the targets of a release come from different versions, each version has runs of its own.
- A mistake in how the plugin translates code can be fixed for these apps. A kind of change that the plugin of the release does not notice stays unnoticed, because that plugin decides what has changed.
- The runtime in the app stays the one of the release. A mistake in the interpreter needs a new store build.
- The code that the Gradle plugin generates (`OverdubApp`, the templates) is of the current version. It is compiled against the runtime of the release, so it must not need anything newer.
- A release that was built before format 6 does not name its version and is refused.
- The tests of the compiler plugin can run with a second plugin for all store builds, whose hashes are all different (`-Poverdub.otherPlugin=true`). They have to behave in the same way. An update can contain more functions than it needs, but never fewer. They can also run with the plugin of beta.10, the first version with format 6 (`-Poverdub.otherPlugin=released`). What cannot work with these apps is in a list with reasons, `released-failures.txt`, so that one more is noticed. After the first stable release, they should use that one from Maven Central.
- `FrozenAppTest` keeps apps as they are in the store, with their runtime and manifest, and makes updates for them with the current code. It fails if an entry point expects something else than before or if the plugin needs a function that this runtime does not have. Whoever has to make them again has broken all apps in the store, unless `Op.FORMAT` or the Kotlin version is a new one.
