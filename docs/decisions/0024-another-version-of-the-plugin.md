# ADR 0024: A fixed plugin can update apps that are already in the store

- **Status:** accepted
- **Date:** 2026-12-31

## Context

An update build compares the new source with the manifest of the release. The manifest has a hash for every function, made from the bytecode that the compiler plugin generates. Another version of the plugin can generate other bytecode for the same source, so its hashes say nothing about a change. That is why the update build refused every release of another plugin.

This was safe, but it had a price: a mistake in how the plugin translates code could never be fixed for an app in the store. Its updates had to be built with the old plugin, mistake included, until the users had a new app.

Whatever takes the place of that rule must never take changed code for unchanged. The app would silently keep the old code.

## Decision

**The plugin of the release says what has changed. The current plugin writes the update.**

The plugin of the release can describe the new source as well as the old one, with the same kind of hash. It is on Maven Central for good, and since format 6 the manifest names its version. So `overdub update` builds three times if the release comes from another version:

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

- An update for such a release takes about three times as long. `overdub update` does it without being asked. A plain `./gradlew overdubUpdate` refuses and names the command.
- A mistake in how the plugin translates code can be fixed for these apps. A kind of change that the plugin of the release does not notice stays unnoticed, because that plugin decides what has changed.
- The runtime in the app stays the one of the release. A mistake in the interpreter needs a new store build.
- The code that the Gradle plugin generates (`OverdubApp`, the templates) is of the current version. It is compiled against the runtime of the release, so it must not need anything newer.
- A release that was built before format 6 does not name its version and is refused.
- The tests of the compiler plugin can run with a second plugin for all store builds, whose hashes are all different (`-Poverdub.otherPlugin=true`). They have to have the same results. After the first release with format 6, the tests should also use that one from Maven Central.
