<h1>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="assets/logo/logo-full-dark.svg">
    <img src="assets/logo/logo-full.svg" alt="Overdub" height="96">
  </picture>
</h1>

Over-the-air updates for Compose Multiplatform apps.

For Kotlin on .NET 10, see the experimental [DotKt integration](modules/dotkt/README.md).

Your app ships fully native. An update replaces only the functions you changed and runs them in a small interpreter; everything else stays native. In music, an overdub is a new part recorded over a finished track that itself stays untouched.

> [!WARNING]
> Overdub is an experiment. It has only been tried in test builds of a few apps and on two phones, an iPhone 15 and a Pixel 11 Pro. Its Kotlin API, compiler options and update format will change. Do not ship it in an app people rely on.

## How it works

1. **Store build.** A Kotlin compiler plugin runs after the Compose compiler. It puts a cheap check at the start of every app function, generates direct calls to the library API that later updates may use, and writes a manifest of the build.
2. **Update build.** The plugin compiles the changed source, compares it with the manifest and writes only new and changed functions as bytecode.
3. **On the device.** The runtime loads the update. A changed function runs in the interpreter, on the same heap, the same objects and the same Compose runtime as the native code, so `remember`, state and animations work as usual.

There is no JavaScript engine, no second heap and no downloaded native code. If the plugin cannot translate a change, or the installed app has no entry point for a call, the update build fails and names the file and line.

## Modules

| Module | Content |
|---|---|
| [`overdub-gradle-plugin`](modules/gradle-plugin) | Gradle plugin that sets all of this up in an app |
| [`overdub-compiler`](modules/compiler) and [`overdub-compiler-kotlin24`](modules/compiler-kotlin24) | Kotlin compiler plugins for 2.5.0 and 2.4.21. They instrument the store build and write updates |
| [`overdub-runtime`](modules/runtime) | Interpreter, loader and stored updates for JVM, Android, iOS and macOS |
| [`overdub-cli`](modules/cli) | Command line tool: building updates, keys, publishing, inspecting, hot reload |
| [`overdub-dev`](modules/dev) | Hot reload and optional process diagnostics in debug builds |
| [`overdub-dev-ui`](modules/dev-ui) | Optional Compose bar and server picker for development |
| [`overdub-scene`](modules/scene) | Isolated desktop Compose fixtures for agents |

[`samples/counter`](samples/counter) is a small app for the desktop, Android and iOS with all of it. [`docs`](docs/decisions/index.md) explains why things are the way they are, and [`benchmarks`](docs/benchmarks.md) shows how fast and how large they are.

## Use it in an app

Use the same version of the CLI and the Gradle plugin. The CLI can have Gradle find the app and check the setup. Make the plugin and dependencies available in your repositories first, as described below.

```sh
overdub init --dry-run --release 1.4.0
overdub init --release 1.4.0
overdub doctor
```

In a build with several Kotlin Multiplatform modules, add `--module :shared` to select the one that starts the app. [Project setup](docs/setup.md) explains what changes and how to diagnose a missing plugin or target.

Apply the plugin to the module with your shared code, next to the Kotlin Multiplatform and Compose plugins:

```kotlin
plugins { id("at.quickme.overdub") version "0.1.0-beta.10" }

overdub { release = "1.4.0" } // the version in the store
```

For beta.10, download [the Maven repository](https://github.com/BierDav/overdub/releases/download/v0.1.0-beta.10/overdub-maven-0.1.0-beta.10.zip) from [GitHub Releases](https://github.com/BierDav/overdub/releases) and unzip it into `overdub-maven/` next to `settings.gradle.kts`. Add that folder to both lists of repositories in `settings.gradle.kts`. Keep your other repositories for dependencies.

```kotlin
pluginManagement {
    repositories {
        maven("overdub-maven")
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
dependencyResolutionManagement {
    repositories {
        maven("overdub-maven")
        mavenCentral()
        google()
    }
}
```

Starting with beta.5, GitHub Releases and GitHub Container Registry (GHCR) carry the same CLI and Maven ZIPs. Only stable versions will also go to Maven Central. For a stable version published on Maven Central, you can omit the two local `maven("overdub-maven")` entries and keep `mavenCentral()` in both blocks.

<details>
<summary>Download from GitHub Container Registry</summary>

`ghcr.io/bierdav/overdub:0.1.0-beta.10` is an OCI artifact with two named ZIP files. If GitHub requires authentication, use an account with package read access. With [crane](https://github.com/google/go-containerregistry/tree/main/cmd/crane) and jq, download and extract the Maven repository like this.

```sh
version=0.1.0-beta.10
repo=ghcr.io/bierdav/overdub
file=overdub-maven-$version.zip
digest=$(crane manifest "$repo:$version" | jq -er --arg file "$file" \
    '.layers[] | select(.annotations["org.opencontainers.image.title"] == $file) | .digest')
crane blob "$repo@$digest" > "$file"
unzip "$file" -d overdub-maven
```

Use `overdub-cli-$version.zip` for the CLI. The [deployment server](server/README.md) has its own runnable image at `ghcr.io/bierdav/overdub-server:0.1.0-beta.10`.

</details>

An app takes only updates that are signed with one of its keys. Make them once, with the [command line tool](#bring-it-to-the-app), and set where the updates will be:

```sh
overdub keygen          # with a deployment server also: --server https://overdub.example.com/shop
```

It shows two recovery codes and asks for them again, so run it yourself in a terminal. Or let it [put them into a safe store](#codes-that-nobody-sees) that you already have.

```kotlin
overdub {
    release = "1.4.0"
    publicKeys = listOf("BDq…", "BKx…")          // the line that `overdub keygen` printed
    server = "https://updates.example.com/shop"   // a domain that you will keep
}
```

Read [the two keys](#the-two-keys) before the first store release, because nobody can change them in an app that people already have. Then [start the updates in the app](#start-the-updates).

Every normal build can now take updates. For the one that goes to the store, run this and commit the folder `overdub/1.4.0` that it writes. No update of this release is possible without it:

```sh
overdub release
```

The [CLI](#bring-it-to-the-app) runs `./gradlew overdubRelease` and shows its output. A computer keeps only the targets that it can build. For iOS that is a Mac.

If your app has several modules, apply the plugin to every one that updates should be able to change. In the others this line is all:

```kotlin
plugins { id("at.quickme.overdub") } // without `release`: that is for the module that starts the app
```

One update then contains the changes of all of them. Nothing else in the app is different.

To make updates, change the code and run this in your project, with the [command line tool](#bring-it-to-the-app):

```sh
overdub update
```

It builds one for every release in the folder `overdub` and for every target that this computer can build:

```
release  target    result
1.3.0    desktop   needs a store release
    libraries changed since the store build: org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm: 1.10.2 -> 1.11.0
1.4.0    desktop   update, 12 KB, 3 functions
1.4.0    iosArm64  not built, not possible here or no longer a target

This can go out as an update for some apps. The others need a store release. Not every target was built.
```

The updates are in `build/overdub/updates/<release>/<target>.ovd` of the module that starts the app, and the text file next to each lists what it contains, or every reason why there is none. Each run empties this folder first. The command fails if a change cannot be an update for one of the releases. `--release 1.4.0` builds only for this one. Delete the folder of a release that nobody uses any more.

If nothing changed since a release, there is no file for it. So if you publish a change and then undo it in the code, the devices keep the update until you [take it back](#bring-it-to-the-app).

Without the tool, `./gradlew overdubUpdate -Poverdub.mode=patch` builds the updates for one release, the one in the build file or in `-Poverdub.release=1.3.0`, into `build/overdub/patch/<target>/update.ovd`. `overdubUpdateIosArm64` does it for one target.

If your build generates code that depends on how you call Gradle, such as a debug flag, make sure an update build generates the same code as the store build. Otherwise that code counts as changed. `overdub update` passes on variables such as `ORG_GRADLE_PROJECT_debug=false`.

### Check pull requests

For help with a refusal, see [compiler messages and fixes](docs/diagnostics.md).

This says in every pull request whether it can go out as an update or needs a store release, and why:

```yaml
on: pull_request
permissions:
  contents: read
jobs:
  overdub:
    runs-on: macos-15 # or ubuntu-24.04, without the targets for iOS
    steps:
      - uses: actions/checkout@v7
        with: { fetch-depth: 0 } # to see what else changed since the release
      - uses: actions/setup-java@v6
        with: { distribution: temurin, java-version: 21 }
      - uses: BierDav/overdub/check@v0.1.0-beta.10
```

The answer is on the page of the run. The check fails if the code does not compile, but not because a change needs a store release. It needs no secret, so it also works for forks. If your Gradle project is in a folder, add `with: { project: app }`. Everywhere else, `overdub update --check` does the same.

The check sees the modules with the plugin, with their Java sources and resources, and everything that they use. A change in the Xcode project or in the module of the Android app needs a store release, too. The check cannot tell what such a change means, so it only names the files that changed since the commit of the store build, such as `Info.plist` or the `project.yml` of XcodeGen. Commit everything before `overdub release`: otherwise the check can only go by the commit that brought the files of the release. The same happens if a squash has lost the commit, and the check says so. Write a commit with the same code into `overdub/<release>/<target>.commit` then. The check does not look into Git submodules.

More files can matter for your app, such as `gradle.properties`, `gradle/libs.versions.toml` for a library that only the Android app module uses, or `build-logic`. They also change for other reasons, so you name them, from the top of the repository: `overdub update --check --store-file gradle.properties --store-file 'build-logic/**'`. A pattern that fits no file is named, too. With `--fail-on-store-files` the command ends with an error if one of all these files has changed, or if Git does not have the history to say so. That also goes for `--check`, where code that needs a store release is still no error. The action has the inputs `store-files`, with a pattern in each line, and `fail-on-store-files: true`. Nothing sees what your build gets from elsewhere, such as a server address from a variable of the CI.

### Bring it to the app

Every [release](https://github.com/BierDav/overdub/releases) has the command line tool as `overdub-cli-<version>.zip`. Unzip it and start `overdub-cli-<version>/bin/overdub`. It needs Java 17 or newer.

```sh
overdub keygen                                                # once, see below
overdub update                                                # builds the updates
overdub publish --key overdub.key --to public/                 # signs them
overdub inspect update.ovd                                    # what is in it?
overdub withdraw <build> --key overdub.key --from public/     # back to the shipped app
```

`publish` uses the files that the last successful `overdub update` wrote. It checks their contents again before signing. A new run clears the list, even if it fails or uses `--check`. Check the table for targets your computer could not build. To combine results from different machines or pick individual builds, pass the files explicitly, for example `overdub publish desktop.ovd iosArm64.ovd --key overdub.key --to public/`. Use `--project path` on `release`, `update` and `publish` if the Gradle project is elsewhere.

Serve `public/` with any web server, at the address that `server` in the build file has.

### Start the updates

The plugin generates `OverdubApp` in the module with `release`. The app needs one call at the start and one in the UI:

```kotlin
import at.quickme.overdub.app.OverdubApp

// Before anything else. On Android, call this at the start of Application.onCreate().
OverdubApp.start(noBackupFilesDir.path)

@Composable
fun Root() {
    OverdubApp.UpdateEffect() // first, so that it also notices a UI that hangs
    App()
}
```

On Android, `attachBaseContext` is too early for Overdub to watch how activities save and restore state. In the activity's saved state, Overdub reserves `at.quickme.overdub.version`. Leave keys starting with `android:` to Android.

`start` installs the stored update and asks the server for the next one in the background, once per process. On Android, the manifest of the **release** build needs `<uses-permission android:name="android.permission.INTERNET" />`, and no update can add it later. All processes of an app can call it, for example one for push messages. If your desktop app hands links to a window that is already open, do that before `start`: a process that ends without `confirm()` counts as a start that did not work, and after two or three of them the update is gone. The new update is used from the next start on. Pass a folder that stays: `noBackupFilesDir` on Android, Application Support on iOS. On iOS, Overdub leaves its files out of the backup.

`UpdateEffect` says that the app works after five seconds. For a health check of your own, call `Updates.uiStarted()` when the UI appears and `Updates.confirm()` when the app works. This also works without Compose. Starts without a UI, for example for a push message, need nothing.

An app takes only updates that are signed with one of its keys, made for exactly this build, and newer than all it had before. An update can have up to 64 MB. The address has to be `https`, except on this computer. A wrong key or address in the build file stops the build. A wrong key that you pass to `start` throws an `IllegalArgumentException`.

**What happened** goes to `onEvent`, for your logs. By default it is printed.

```kotlin
OverdubApp.start(directory, onEvent = { log.info("${it.kind}: ${it.message}") })
crashReporter.setTag("update", "${Updates.running}") // the number that `overdub publish` shows
```

**Crash reports** need one more thing. An update runs in an interpreter, so the normal stack trace does not name its functions. `Updates.describeCrash` does, with file and line, and without messages. With Sentry on Android, for example:

```kotlin
options.setBeforeSend { event, _ ->
    event.throwable?.let { event.setExtra("overdub", Updates.describeCrash(it)) }
    event
}
```

It has to run in the process that crashed. On iOS, call it where your app gets the Kotlin exception, such as `setUnhandledExceptionHook`: a report that is written after the next start does not have it any more. Set such a hook before `start`, or call the one that it returns, or Overdub does not notice the crash and cannot go back. The release is the same for all of its updates, so send the number of the update as a tag.

The last event of a check is also its result. Worth a report are `REFUSED`, `WENT_BACK`, `STORAGE` and `WARNING`. A `REFUSED` that says "a later key has ended the one that signed it" can mean that somebody uses a [stolen key](#when-a-key-is-stolen) and can write to your server. It is harmless if you have changed the key yourself and the server or a cache still offers an older update. So compare its number with those that you have published. If your crash reporter starts later than the updates, let the events wait: `val events = Channel<UpdateEvent>(Channel.UNLIMITED)` and `onEvent = { events.trySend(it) }`.

**When to ask** is up to you. An app that stays open for days should ask again. To ask only on Wi-Fi, pass `checkNow = false` and do it yourself:

```kotlin
// in a coroutine, on any thread
if (Updates.check().kind == UpdateEvent.Kind.READY) restartWhenIdle()
```

`Updates.accept(bytes)` takes an update that the app has fetched in its own way.

**Builds without keys,** such as those on a developer's computer, start as usual and take no updates. The same goes for `-Poverdub.mode=off`. If the keys or the address are only known at the start, pass them: `OverdubApp.start(directory, publicKeys, server)`. They take the place of those in the build file, so pass the backup key as well. `overdub publish` can only check its key against the build file, so prefer that for the store.

**From Swift,** default arguments do not exist. Put a function into your shared code and call that:

```kotlin
fun startUpdates(directory: String) = OverdubApp.start(directory)
```

#### The two keys

The app in the store trusts exactly the keys that it was built with. Nobody can change that later, so do this before the first store release.

- **`overdub.key` signs every update.** Keep it secret, for example as a secret of your CI.
- **The backup key is for the day when the first one is lost or stolen.** It is only in `overdub.keys`, never in plain text.

**`overdub.keys` has both keys, encrypted.** Each has a recovery code of its own. Keep the first code in your password manager and the second one on paper. **If you lose the computer and both codes, nobody can ever update the installed apps again.**

- **The file has to be in a second place.** With `--server`, the [deployment server](server/README.md#the-signing-keys) stores it and it is in every backup of its database. The server cannot open it. You then need a sign-in to the console that works without this computer. Without a server, put the file where your backups are, for example into a private repository. Not into a public one.
- **Type a code only into the `overdub` command,** never into a web page, also not into the console.
- **Before each store release,** run `overdub key check` in the app project. Add `--server` to check the copy there. The first code opens the signing key and checks that its backup key is still in the copy. Try the second code separately with `overdub key check --backup-key`. Before the first upload, try both on another computer you trust, using the copy from the second place.
- **Check every warning, even if `key check` succeeds.** It compares the copy with plain `publicKeys` lists and the newest release it finds. It can miss keys from variables, Gradle properties, convention plugins or deeply nested modules. It can pick the wrong app in a project with several apps, or the wrong release if you change the numbering or use names like `20270101090000` or `1.0beta1`.
- **Before uploading,** run `overdub release` with the same commit and Gradle properties as the store build. Pass a property through an environment variable such as `ORG_GRADLE_PROJECT_debug=false`. Open `overdub/<release>/keys` for the exact release you are uploading. Resolve any difference from the two `public` lines in your copy of `overdub.keys`. The keys must match in order, signing key first and backup key second.
- **After `key next`,** put its new list in the build file. With a plain list, the check warns if the newest release still trusts the signing key and the backup key is new. With keys from a property, the check can fail until you keep the new release. Run it again after `overdub release` and resolve any difference before uploading. Keep older copies and their codes for older releases. An older copy can fail the check against a newer build file. If the backup key is in a separate file, only `--backup-key` with its own code proves that it opens.
- **You have keys already,** maybe only one, in an app that is out? Nothing in the app has to change:

  ```sh
  overdub key save overdub.key overdub.backup.key --server https://overdub.example.com/shop
  security find-generic-password -s "<name>" -w | overdub key save - --server …   # from the Keychain of a Mac
  ```

  Then delete the plain backup key. With only one key, nothing can end it if it is stolen. So give the next store release a second one, with `overdub key next overdub.key --file next.keys --server …`.
- **New `publicKeys` in the build file count only for the next store release.** Apps that are out keep theirs, which are in `overdub/<release>/keys`, and an update for them does not change that. So keep the older `overdub.keys` and its codes as long as people use these releases. If a release was built with 0.1.0-beta.10 or before, put its own keys into the build file while you build an update for it.

##### Codes that nobody sees

`keygen`, `key save` and `key next` can also put the codes into safe stores by themselves, such as password managers. Then no terminal is needed. For each code you name two commands: one gets the code on its standard input, the other prints it again. This is for the Keychain of a Mac:

```sh
overdub key save overdub.key --server https://overdub.example.com/shop \
  --store-code '{ printf "add-generic-password -a overdub -s shop-1 -w "; cat; } | security -i' \
  --read-code 'security find-generic-password -a overdub -s shop-1 -w'
```

**This Keychain is only on this Mac.** `security` writes into the login Keychain, which iCloud does not copy to your other devices. If the Mac is gone, so is the code. So use it only if the Keychain is in a backup of yours, or take a password manager that you can open on another computer.

The code of the backup key goes the same way, with `--store-backup-code` and `--read-backup-code`. Use another store for it, one that does not open together with the first. If you leave these two out, the terminal shows only that code, for example for paper. `key check` and `key restore` take `--read-code` for the key that they open.

- **Only what comes back counts.** `overdub` reads each code from its store and opens the file, and the copy on the server, with it. If that fails, it keeps no file and says where a code may be.
- **Nothing that it sees is overwritten.** If there is something already under that name, `overdub` stops, because it could be the code of an older file. But it cannot see into a store that is locked, if the two commands name different entries, or if the read command has a mistake in it. So use a command that never replaces an entry, like the one above. Many others do that without a word, for example `secret-tool store` on Linux.
- **No code is in an argument, a variable, a file or a message.** That is also up to your commands: `security add-generic-password -w "$code"` would show it to every program on the computer. `overdub` shows nothing of what your commands print. If one fails, try it by hand with another text.
- **What you give up:** whoever controls this computer while a store is open can get its code, and with a copy of `overdub.keys` its key, also if `overdub.key` is not here any more. While both stores are open, they can get both. That includes an agent that may run commands. The Keychain of a Mac is usually open for as long as you are signed in, and with the commands above every program of yours can read the code without a question. On paper, the second code is safe from that.

This works on a Mac and on Linux.

**The computer is broken or gone, you have the first code, and nobody else can have read the disk?** Then nothing is lost:

1. Is the server gone, too, restore it from its backup. An old backup brings back tokens that you had revoked, so press "Revoke all tokens" in the console. It also brings back the public key that the app had then. After an emergency that is the stolen one. The right one is in `overdub/<release>/keys`: the second line, if you have ended the first key. Then that backup may also still have the rollout of the stolen key, so do [step 3 of that day](#when-a-key-is-stolen) again.
2. Run `overdub key restore --server …` with the first code and a new token. If you have ended the first key and this copy is from before, it is `--backup-key` and the second code. Without a token, download `overdub.keys` in the console and run it without `--server`.
3. Publish as always.

`openssl pkcs8 -in overdub.keys -out overdub.key` with the code does the same for the first key, without Overdub. It reads only the first key in the file, and says "bad decrypt" if that one has another code. So keep only the part from `overdub keys 1` on that belongs to your code, if the file is from the server and has several copies. For the backup key, remove the block of the first one before. It does not notice if somebody has changed the file, so compare the public key.

**Only one code is lost, and nobody has found it?** Then the keys are still good.

- **The first code, and you still have `overdub.key`:** run `overdub key save overdub.key --file first.keys --server …`. That gives this key a new code. **Keep the old `overdub.keys` and the second code as well.** The backup key is only in that file.
- **The second code:** the backup key is lost with it. The first one goes on signing, but nothing can end it if it is stolen. So give the next store release a new backup key, with `overdub key next overdub.key --file next.keys --server …`.

**The computer is gone together with the first code,** for example because that code was only in its Keychain? Then the backup key takes over, and the installed apps go on getting updates:

1. On another computer, take the project with its folder `overdub/` and get the copy of `overdub.keys`: with a sign-in to the console, or from your second place.
2. Follow [the list below](#when-a-key-is-stolen) with the second code. If somebody else may have the computer, do all of it, because the first key was on its disk. If nobody can, leave out step 3, and take the first key out of your CI only after step 2 has worked: it may be the last copy.
3. **Make a store release soon,** with the `publicKeys` that step 5 prints: the backup key is the first one there, and a new one is the second. Until then nothing can end the key that signs now, and a new installation trusts the old first key until it sees an update.

#### When a key is stolen

Do this if somebody else may have the first key, its code or your computer, or if the first code is lost with the key. Whoever has a code needs only a copy of `overdub.keys`, so do not wait until you know that they have one. For **every release that people still use**:

1. **Close the door.** Take the first key and every token out of your CI. With a [deployment server](server/README.md), which has to be of the same version as your `overdub`:
   - If somebody else may have your computer, sign it out first. The console may be open on it, for up to seven days, and "Revoke all tokens" does not end that. End its access to GitHub or Gitea and to the provider that you sign in with. Then change `OAUTH_SESSION_SECRET` of the server, also `OVERDUB_ADMIN_TOKEN` if it was on that computer, and restart the server.
   - Enter the public key of the backup key in the settings of the app. It is the second line of `overdub/<release>/keys`. Your build file may have a newer one, which these apps do not know. Do not take it from a downloaded `overdub.keys`: a thief could have written that line. From then on the server takes nothing of the first key. A rollout that already runs goes on until step 3, so do that right away.
   - Press "Revoke all tokens" there: with a stolen one, the thief may have made more. Look at the page again: none may be left. Then make a new one for yourself as `OVERDUB_TOKEN`. Not for CI yet. If you use tracks, [set them up again](server/README.md#tracks-for-branches) with `--replace` later.
   - If the app has a repository, press "Read … again" under "Builds in use", signed in with an account that can read it. Then step 3 can name the builds of your releases first.
   - If step 3 gets no answer, look whether there are tokens that are not yours, and restart the server: an upload that began before may still hold it up. If its disk is full, nothing works, so give it more room first.
2. **Get the backup key** with its code: `overdub key restore --backup-key`, with `--server …` or with the `overdub.keys` that you have downloaded. With only one key there is nothing that ends it: revoke all tokens, replace the key in CI, and ship a store release with two new keys.
3. **If the key was stolen, end it for everybody at once.** Name all builds of these releases, each is in the first line of `overdub/<release>/<target>.manifest`. A server stops and lists builds that would keep their updates. If only builds that are not yours are left in that list, add `--leave-others`. The apps run as they were shipped from the start after their next check. After a loss you can skip this.

   ```sh
   overdub withdraw <build> <build> --key overdub.backup.key --retire-earlier-keys --from public/
   overdub withdraw <build> <build> --key overdub.backup.key --retire-earlier-keys --server https://overdub.example.com/shop
   ```

   "Take back" in the console is not enough: the way back of a rollout was signed with the same key as the rollout. If somebody has already pressed it, do this step all the same. It goes first.
4. **Publish your update again** with `overdub update` and `overdub publish --key overdub.backup.key --retire-earlier-keys`, and `--to` or `--server` as always. On a server it follows the plan of the app. If you did not change that, it takes at least three days until everybody has it, and longer while too few devices have run it. Go on by hand in the console to be faster.
5. **Make the next backup key** with `overdub key next overdub.backup.key --file next.keys --server …`. It keeps both keys with two new codes and prints the `publicKeys` for the next store release.
6. **Only for [APKs and tracks](docs/tracks.md) on Android:** their `publicKey` is one key. Set it to the backup key. Installed apps refuse an APK that is signed with it, so people install the next one by hand or from the store. Updates reach them as described above. 
   Step 3 does not end an APK that the thief has uploaded, so look for one in the console. Android refuses it where the app is installed, but new people get it from the link to the newest APK. Publish your own at once and go on by hand until everybody gets it. It needs a higher `versionCode`, or with tracks the same one as always. If the server refuses it because the thief has used the highest number or has set up tracks, publish to another channel and change your links.

**If somebody else may have the second code or the backup key,** nothing ends that one: it goes before the first. So do not enter it on the server, where the first key stays the right one. Do step 1 without the public key. Then make another backup key with `overdub key next overdub.key --file next.keys --server …`, and ship a store release with it soon. Apps of older releases trust the stolen one until people install the new one, so until then whoever has it and can write to your server can reach them. If somebody may have both keys, the store release needs two new ones.

Every app that takes an update of the backup key never takes one of the first key again, not even with a higher number, and does not go back to an earlier one. An app that has already downloaded an update of the first key may start once more with it.

An app that has not yet seen an update of the backup key still trusts the first one. So whoever has the stolen key **and** can write to your server can still reach new installations of that release. Only a store release without the stolen key ends that.

`overdub release` keeps the public keys with the manifests, and `publish` and `withdraw` refuse a key that the release does not trust.

### One compilation for several installed builds

With the current Gradle plugin, regular updates start as a universal archive. Rebuild the app and record a new release before using this format. Your project still decides whether to enable updates, which hosts to trust, when to check and what UI to show.

**Production.** Run `overdub update` as above. It reuses the archive across compatible releases of the same target. Each known build gets a compact `.ovd` with its own call numbers and only the bodies it needs. Publish those files to a static site or the rollout server. A static site can answer in one request. Allow revalidation of `current.ovd` and `latest` and serve missing files as 404. An ETag lets an unchanged check return 304.

**Live previews.** Give your coworker the `overdub://dev/…` link printed by `overdub dev`. The host links on the first request from a known build and caches that result until the next edit. It knows its own build and releases kept in the project. Pass `--manifest path/to/desktop.manifest` for another trusted build. A compatible build unknown to the host can pick the pieces it needs on the device. It needs its inventory for this. Builds with `overdub-dev` embed it by default. Set `overdub { embedInventory = true }` to embed it explicitly or `false` to keep just a fingerprint. Pass `server = null` to `OverdubDev` to leave the preview.

**Signed previews.** To let a build made tomorrow try today's PR, publish the archive instead of an exact file. Use a separate directory for each preview or channel. An exact update takes precedence over a family preview in the same directory.

```sh
overdub update --release 1.4.0
overdub publish --preview --key preview.key --to public/pr-42/   # from `overdub keygen --one preview.key`
# For another build without an embedded inventory, add its inventory at any time
overdub inventory shared/overdub/1.5.0/desktop.manifest --to public/pr-42/
```

Use a key of its own for previews: every app in the store that trusts the key would take them, too. Serve the whole directory, and pass its URL and the preview key to `start` in the build that shows it. The device verifies the signed index, checks each piece by SHA-256 and keeps the files needed for offline use and rollback. `overdub withdraw` takes the family ID printed by `publish`. The rollout server uses exact files. Publishing an archive without `--preview` links for its reference build.

**Compatibility.** Entry numbers can move. A missing helper can run interpreted for a direct, final call. Independent fields with literal initializers can change order. The same JVM module can change version when its sole compile and runtime JAR is byte-identical. Targets, toolchains, other installed modules, native requirements, initialization, Compose slots and bundled resources still matter. The compiler can add Kotlin code and resources under the usual patch checks. New platform permissions, entitlements and missing native APIs need another app build. See [ADR 0016](docs/decisions/0016-link-for-the-installed-build.md).

### To a few devices first

With the optional [deployment server](server/README.md), an update goes to 1 % of the devices, then to 10 %, then to all, or to your staff first. It pauses by itself if the update crashes, and you can watch it and take it back in a console. In the app only the address changes:

```sh
overdub publish --key overdub.key --server https://overdub.example.com/shop
```

Two things are there for it. Without the server they do nothing:

```kotlin
OverdubApp.start(directory, groups = setOf("staff"))
Updates.signal("checkout-done") // pause if this comes less often with the update
```

**For the store's privacy forms.** When the deployment server asks for a check-in, it gets the build ID, platform and a random installation ID that stays the same across store releases. The app reports which update runs and whether it has worked, the last update it went back from, group names and counts for each signal and update. For the last crash while an update was running, it sends the update number, exception types and stack trace without exception messages. Keep personal information out of group and signal names. The deployment server does not store IP addresses, but a reverse proxy may. A folder of static files gets no check-in.

### If an update does not work

The app goes back to the last update that worked, or to what you shipped. You do not have to do anything for that, except for using `UpdateEffect()` or calling `uiStarted()` and `confirm()` yourself.

- **A new update** is gone after one uncaught exception, or after two starts that did not come as far as `confirm()`, because the app hung or crashed outside of Kotlin. On phones, a start that came through without a UI does not count.
- **One that has worked before** is gone after three runs in a row that ended like this.

It is not downloaded again. Publish a repair, and the apps get it like every other update. `onEvent` says what happened, for your logs.

Three things to know:

- Without `UpdateEffect()` or `confirm()`, an app never knows that an update works. On the desktop it then gives up every new update after two starts. After 30 seconds, the app prints a reminder, also without an update.
- A phone app that hangs between its start and its UI is not noticed. If much happens there, call `Updates.uiStarted()` at the beginning of `Activity.onCreate`.
- If you pass `checkNow = false`, call `check` early. If the app crashes, the repair should arrive before that.

[ADR 0009](docs/decisions/0009-updates-go-back-by-themselves.md) explains the rules.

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
- **Resources of Compose:** new and changed texts, images, fonts and files from `files/`, also those for a language, for dark mode or for a density. Native code that has not changed shows the new image, too. An update contains only the files that differ, and `Res.readBytes` no longer finds a file that you removed.

All of this also works from one module to another, if both have the plugin: a new function in `:core` that a changed screen in `:feature` calls, or a new field, a new default value and a changed inline function that `:feature` uses. The same goes for the images, fonts, texts and files of `:design` that `:app` shows, also if `:app` gets the resource library of Compose only through `api` in `:design`.

### Test an app

`-Poverdub.mode=force` builds the app and an update that contains every function. Run your tests with that update installed: they have to pass just like without it.

## Android development APKs

[Install a new development APK](docs/android-apk.md) when a preview needs a native change, or whenever CI publishes a newer version. Use `overdub publish-apk` with a static directory, a live dev host or the rollout server. Android can request confirmation. With optional Shizuku support, the development app can install its own upgrades after you authorize it once.

## Hot reload

### Built-in controls

Use Java 21 and the plugin and CLI from beta.10 or later. For Android with Overdub included [from a checkout](#use-a-checkout), set `export GRADLE_OPTS="${GRADLE_OPTS:-} -Dorg.gradle.project.overdub.android=true"` in both terminals so Gradle builds the Android library.

1. Add `at.quickme.overdub:overdub-dev-ui:0.1.0-beta.10` to the **development build only**. It includes `overdub-dev`. For an Android app use `debugImplementation` and put the wrapper below in `src/debug`. In `src/release`, define the same `Root()` with `OverdubApp.UpdateEffect()` and `App()`. For shared code, see [separate development and release sources](docs/proposals/hot-reload.md#development-only-sources).
2. Wrap the app once at the window edge, outside your app’s own inset padding.

```kotlin
import androidx.compose.runtime.Composable
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.ui.OverdubDevFrame

@Composable
fun Root() {
    OverdubDevFrame(OverdubApp) { App() }
}
```

3. Build and start the development app. On Android, compile against API 37.1 or later, enable edge-to-edge drawing and give the debug app the `INTERNET` permission.
4. Run `overdub dev` in the app checkout. Open the bar and choose **Use the build computer** to start. For another checkout, paste its link and compare the key or fingerprint with the owner’s terminal before connecting. A server can run code with the app’s permissions. Use test data.

The frame starts disconnected. With `OverdubDevFrame(OverdubApp, connectAtStart = true) { App() }` it connects to the build computer at every start. Tap the bar to switch servers, hold the current edit in memory, resume or stop. Stopping restores the original code. Changes to data remain. In landscape, tap the left rail for the full status. On desktop an icon floats to the left of the window. Point at it for the status and click it for the controls. This also works in windows of [Nucleus](docs/proposals/hot-reload.md#nucleus). On Android TV, an unhandled Menu press opens the panel. [Full-screen players](docs/proposals/hot-reload.md#tv-players) can use their own settings. The controls follow the system theme unless you pass `darkTheme`. The status icons of a phone follow the bar while it is below them, whatever color the app sets, and [return to the app](docs/decisions/0025-status-icons-follow-the-bar.md) in landscape. For custom shells, use `OverdubDevSession` with `OverdubDevBar`. Keep the session at the window root, outside `Scaffold` content, `BoxWithConstraints` and lazy layouts. Otherwise a save can reset the app state and connection. [Try the counter sample](docs/proposals/hot-reload.md#in-app-controls).

### Your own controls

The same updates can show every saved change in the running app, with its state. Add `at.quickme.overdub:overdub-dev`, in the version of the plugin, to your **debug build only** and put this around your UI:

```kotlin
OverdubDev(OverdubApp) { App() }
```

To preview another checkout, pass the trusted `overdub://dev/…` link printed by `overdub dev` as `server`. With this lower-level API your app supplies the picker, link handling and approval. A link identifies a computer that can run code with the app's permissions. **Never connect automatically to an incoming link.** Verify the key with its owner or use an allowlist. Keep `overdub-dev` out of production.

```kotlin
OverdubDev(OverdubApp, server = selectedLink, onStatus = { status = it }) {
    App()
}
```

Choose another link to switch sources. Set `selectedLink` to `null` to end the preview and restart the UI with the original code. Preview code stays in memory. It shares the app's files, database and backend, so use test data. While a host is offline the last preview stays on screen. `DevStatus.REQUIRES_NEW_BUILD` means the selected host cannot serve this app's native interface.

Start the app, then run `overdub dev` next to it (this needs Java 21). The app finds your computer over a cable, in the same Wi-Fi and from any other network, and goes on when you unplug the phone. With the small sample a change takes 1 to 3 seconds, also on a real iPhone. [The proposal](docs/proposals/hot-reload.md) says how it works, what is missing, and which other tools there are.

### Preview in a release that runs already

A new checkout need not build the app again. If the device runs a build whose files `overdub release` has kept, `overdub dev` compares your changes with those:

```sh
overdub dev                                    # nothing built here: asks the running app which release it is
overdub dev --release 1.4.0 --target android   # or say it, also next to a build of your own
```

The files are `overdub/<release>/` in the module that starts the app. If CI builds your releases, download its files to there. With a deployment server, [`overdub share --live`](docs/tracks.md#live-previews-by-link) does that by itself. The app needs `overdub-dev` and has to choose the printed `overdub://dev/…` link, because it was built with the key of another computer. Libraries, and modules without the plugin, have to be the same as in the release. Otherwise `overdub dev` says what differs.

For a local JVM build, `overdub dev` prepares the first comparison before it says it is waiting for changes. The app can ask during setup. It receives updates once Gradle finishes the first build. After a failed build, save the repair to try again.

On the JVM, `overdub dev` keeps the last comparison. After a function body edit it compares the changed file, its source dependencies and the generated templates. If callers need the same exports, the app only links the parts again. Changes to declarations, initializers or resources can require a full comparison. Run Gradle with `--info` to see why, or set `overdub.incremental=false` in `gradle.properties` to use the original full compile.

Android and native targets still compile entire modules. Gradle also runs the prerequisites of each compile task. Keep slow steps needed only for packaging, such as building native libraries, out of its inputs.

### Agent tools

[Inspect a paired development app or run parallel Compose scenes](docs/agent-tools.md) with `overdub dev --tools` and `overdub agent`. An agent can check which revision actually drew, inspect recent lifecycle events and query app-defined state while the OS lets the process run. For interactive checks each scene gets its own JVM, pinned code and control file. No virtual display or device permission is required for a scene.

## Compiler options

The Gradle plugin sets these. Plugin ID `at.quickme.overdub`, ordered after `androidx.compose.compiler.plugins.kotlin` and the plugins of kotlinx.serialization, Parcelize and Metro:

| Option | Meaning |
|---|---|
| `mode` | `host` for the store build, `patch` for an update, `dev` for hot reload, `force` for a test update with every function |
| `host` | Name of the host object, such as `com.example.Host` |
| `manifest` | File the store build writes and the update build reads. Keep it for every release |
| `out` | The update |
| `version` | Version of Overdub. A store build keeps it, so that an update build can find the same plugin again |
| `described` | Only if another version built the release: a folder with `release.manifest` and `this.manifest`, which the two plugins wrote about the new source ([ADR 0024](docs/decisions/0024-another-version-of-the-plugin.md)) |
| `label` | Name of the release, for people |
| `report` | Optional text file that lists what the update contains |
| `refused` | Optional text file for the reasons why a change cannot be an update. Without it, they are errors of the compiler |
| `contents` | Optional text file that lists what else is in the app, such as libraries. It becomes a part of the ID of a store build |
| `keep` | Regular expression for what always stays native: the name of a file such as `Audio.kt`, the full name of a class or the name of a top-level declaration. Updates that change it are refused |
| `full` | `1` puts the whole module into the update instead of only the changes |
| `resources` | Directories with the files that Compose prepares, one for each source set and separated like a class path |
| `absent` | File with packages that the finished app may not contain |
| `part` | Name of the module, if another one starts the app. `out` is then a part of the update |
| `modules` | File that names the data of the other modules, one path in each line: their manifests, or for an update their parts. After a tab come the modules without the plugin that use it, and after another one `compileOnly`, if only another module brings it into the app |

Plugin ID `at.quickme.overdub.surface`, ordered before the Compose compiler, takes `host`, `absent`, `modules`, `api` (a package, or `package/Name`; can be given more than once), `defaults` and `libraries`. `defaults=off` leaves out what every store build offers, for the modules that do not start the app. With `libraries=off`, updates can use only the packages that every store build offers and what the app already calls, which makes the store build smaller.

## Develop

### Use a checkout

To try a change to Overdub in an app, or a version that is not released, include a checkout of this repository in the `settings.gradle.kts` of the app. Then the plugin needs no `version`:

```kotlin
pluginManagement { includeBuild("../overdub") }
rootProject.name = "MyApp"
includeBuild("../overdub")
```

`./gradlew :overdub-cli:installDist` builds the command line tool into `modules/cli/build/install/overdub/bin/overdub`.

### Build and test

You need JDK 17 or newer. Building the runtime for iOS also needs a Mac with Xcode.

```sh
./gradlew :overdub-compiler:test             # small apps that get updates
./gradlew :overdub-compiler:conformanceTest  # Kotlin's own tests, native and interpreted
./gradlew spotlessApply detekt               # format and check
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [docs/testing.md](docs/testing.md). 7,731 programs, almost all of them Kotlin's own tests, give the same result in the interpreter. In four more, the main function cannot be in an update and stays native. 54 do not work yet, and each of those is [listed with its reason](modules/compiler/src/conformanceTest/known-failures.txt).

## Known limits

- The store build gets bigger because of the entry points for updates: a small Android app by 1.5 MB, a small iOS app by 7 MB zipped.
- Whoever controls your web server can keep new updates away from the apps, and offer an old one to an app that has just been installed. Use HTTPS.
- The app goes back after a crash, not after a mistake. An update that shows wrong prices stays until you publish the next one or withdraw it. The [deployment server](server/README.md) can pause it because of a signal of your app.
- After an update, the app can run as shipped again at any start: it went back, you withdrew the update, or another process of the app held the files for too long. So the shipped version has to be able to read what an update has written, for example a migrated database.
- An iOS app links every Objective-C class that your code names, also if it is only the type of a parameter, and those that offered functions of Kotlin libraries use. If a class is newer than the oldest iOS you support, the app may not start there.
- An update changes only modules with the plugin. Those without it are treated like libraries: if one has changed, the update is refused, and the message names it. That also goes for a module without the plugin that contains a constant, a default value or an inline function that has changed in another one, or whose calls would now mean another function, for example because of a new parameter with `@JvmOverloads`. Java code is the same.
- If a class of an update calls `super` of an interface and a class below it, in another module, adds one more interface, the installed app may have no code that fits both. The update is then refused, and the message names the place.
- An inline function with a `reified` type that other modules call cannot be changed. The update is refused, and the message names the function.
- If a call of an inline function of another module has a lambda that suspends, all its other lambdas have to be written there, too: `join({ load() }, { show() })` and not `join({ load() }, ::show)`. Otherwise an update with this call is refused, and the message names the parameter.
- The modules have to belong to the same Gradle build. Those of an included build are libraries, and an update of the app cannot change them. If one of them has a `release`, because it is also an app, set it there only if `gradle.parent` is null. An update of an included app can change only the module with the `release`.
- Overdub does not notice every change in what surrounds these modules: not a text in a module without the plugin that is nothing but the absolute path of one of your source files.
- For iOS and macOS, build updates in the same folder as the release if a source folder lies outside of all modules, or if an included build includes another one. Kotlin writes that folder into the modules without the plugin, so the update is refused elsewhere.
- The update build needs the same Kotlin version as the store build. With another version of Overdub, only `overdub update` can build it, and only if [both have the same format](docs/decisions/0024-another-version-of-the-plugin.md).
- An update cannot contain libraries, Java or native code, nor resources that are not from Compose, such as `R.drawable` on Android. If such a file has changed, the update is refused, and the message names it. A change in the Xcode project, such as in its asset catalog, or in the module of the Android app does not refuse the update, but `overdub update` names these files. Of a Git submodule it only says that it has changed, and it does not know values that come from variables of the CI.
- Resources of Compose have to be read through the accessors that Compose generates or with `Res.readBytes`. The installed app needs a version of Compose with the internal functions `getStringItem` and `getResourceItemByEnvironment` (1.13 has them), and a module with images, fonts or files has to use Compose UI (`org.jetbrains.compose.ui:ui`) and the Compose plugin of Kotlin. Otherwise the update is refused.
- `Res.getUri` always leads to a file of the installed app. If you change a file whose address the app asks for, the update is refused. If it is the address of a web page, that goes for every file in `files/`, because the page can use them. The same goes for an image or a font that the app gives to a function of a library or returns from a member that a library asks, and for every file if the app has a `ResourceReader` of its own.
- Code without the plugin does not see the images, fonts and files of an update. If a module without the plugin is between two that have it and can use a public `Res`, an update that changes an image, a font, a text or a file of that `Res` is refused: apply the plugin there, too, or make `Res` internal. The build does not know who uses the module that starts the app. If such code, for example in the Android app module, uses `Res.drawable.logo` of it, that code still shows the old image. If you add the first variant for the dark theme, a language or a density, it is even an error there. The report of the update has a note if this can happen. If your app keeps a changed image as an `Any`, for example in a `var` or a list, and gives some `Any` to a library, the update is refused, because it could be this image.
- Two modules must not have the same package for their class `Res`: the app can have only one file with a path. If one of these files changes, the update is refused. `compose.resources { packageOfResClass = "…" }` gives a module another package.
- The files of an update stay in memory while the app runs, and they are not compressed. Think of that before you send a font with thousands of characters.
- An update can call the public functions of the packages that the store build offers, not those of others. Of Apple's frameworks these are only the classes that your app uses, and it cannot add a new subclass of one ([native views on iOS](docs/proposals/hot-reload.md#native-views-on-ios)). What asks the user for something, such as `requestRecordPermission` or `requestAccessForMediaType`, is only there if your app calls it: Apple rejects an app that contains the name but no reason in its `Info.plist`. If an update may need such a function later, add the reason and name the class, for example `api.add("platform.AVFAudio/AVAudioSession")`. For the camera, name the function: `api.add("platform.AVFoundation/requestAccessForMediaType")`. Of library functions with more than six optional parameters, only the most common combinations are available, except for `copy` and the text styles of Compose. Otherwise the update is refused, and the message names the function.
- Installing into a running app (`live = true`) can lose the entries of a changed top-level list. If an image gets another variant, such as its first one for the dark theme, an object that already holds the image keeps the old variants, for example an entry of an enum. Prefer the next start.
- A class that an update replaces cannot be a type argument of a library function such as Koin's `single<T>()`. Such an update is refused.
- On the JVM and Android, a constructor may have at most 64 KiB of code. In a class with very many fields, such as a generated one with a thousand fields, Overdub leaves out its checks for the start values. An update that changes one of them is refused.
- A class that exists only in an update, or that an update replaces, has no `java.lang.Class`. An update that asks for it with `X::class.java` or `javaClass`, for example for an `EnumMap`, is refused. `x::class.java` of an object whose type the build does not know throws a `ClassCastException` there. Code that the update does not change gets a class of Overdub if it asks such an object with `a.javaClass`: a log then names it `IO` or `OverdubBridge` with a number, and so does a `toString` of a library that prints the name of the class. The report of the update has a note where the type of `x` or `a` is a class or an interface above one in the update. It has none if the type is `Any` or the class in the update belongs to another module.
- **Apps built by 0.1.0-beta.10 or before** have mistakes that no update can repair. **Ship a new store build before you rely on updates.** It has none of the limits below.

  Some updates crash such an app, and `overdub update` does not say so. This concerns classes that are new in the update, and those where it changes the constructor, the fields or the supertypes. It also concerns every class inside of a function that changes, and in a full update (`-Poverdub.full=true`) every class. Other changes of the code inside of functions are safe. The app crashes when it uses an object of such a class that
  - calls `super` of an interface, such as `super.name()` of your `Shape` or `super.reversed()` of a `Comparator`, if a subclass has one more interface.
  - names an interface and also one that extends it, as in `class A : Round, Shape` with `interface Round : Shape`, and calls `super<Shape>.name()`.
  - has an interface of yours that extends `Map` or `MutableMap`, such as `interface Counts : Map<String, Int>`, if somebody calls `getOrDefault`.
  - calls `super` of an interface of a Java library that is not `public`.

  These apps also do not say enough about some code that an update does not bring itself: the arguments of `super(…)` and `this(…)`, the entries of an enum, and the body of a secondary constructor. An update for them keeps the old behavior, and the build does not say so, if nothing else there changes and
  - two parameters of the same type of this constructor change places. Rename one of them in the same update, or leave their order as it is.
  - two values that it reads change places, such as `val low = 1` and `val high = 2` at the top level or in an `object`. A `const val` is fine.
  - it calls an override such as `Local.tax()` without an argument, and the default value is in an interface of another module and changes.
  - it has a text with `FunctionKeyMeta(`.

  Nor does an update for them notice that only the type in a call without values changes, as from `many<Int>()` to `many<String>()` for `fun <T> many(vararg all: T)`.

  They also do not say what only reflection sees. An update for them does not notice by itself that
  - the type in the `<…>` of an annotated property or function changes, such as `@GET("all") suspend fun all(): List<Song>` of Retrofit to `List<Album>`. Retrofit and Gson would go on with `Song`. Give the function or property a new name, then the update is refused and you know that you need a new store build.
  - the type in `object : TypeToken<List<Song>>() {}` changes, and nothing else in that function.
  - `@Transient` or `@JvmField` comes or goes, repeated annotations change their order, or an annotation moves from `@property:` to `@field:`.
  - an annotation with `@file:` changes, or one in a class inside of a function.
- On the JVM and Android, an array of a class that exists only in an update, or that an update replaces, is an array of its interface or base class of the app: `arrayOf(Line(1))` is a `Shape[]`. It can be only one of them. If `Line` is a `Shape` and a `Named`, and the code of the module has an `Array<Shape>` and an `Array<Named>`, an update is refused that makes an `Array<Line>`. The same goes for an array of arrays if the installed app has none of that type. Use a list or `arrayOf<Shape>(Line(1))`. The build does not see what another module casts such an array to. An array of entries of an enum is never an `Array<Enum<*>>` or an `Array<Comparable<*>>`: an update is refused if it passes one there, as with `sort()` or `maxOf(a, b, c, d)`, but a cast of an `Any` to one of these throws a `ClassCastException`. An update with `x as? Array<Line>` is refused, because it cannot tell such an array from others. Use `x as? Array<*>` and check the elements.
- If an update adds or changes an entry of an enum, it brings its own version of the whole enum. All Kotlin code of the app gets the new entries, also code that the update does not change, and `==`, `when` and `compareTo` work. An entry of such an enum is not a `java.lang.Enum`. The update is therefore refused if the enum is `@Serializable`, if an entry goes where code takes any enum, such as `EnumSet.of`, an own `fun <T : Enum<T>> show(entry: T)`, a variable of the type `Enum<*>` or a `Bundle`, and if an entry could meet a check such as `is Enum<*>`. An enum that exists only in the update and has an interface of the app cannot be sorted or compared by libraries unless an enum of the installed app has the same interface; the build refuses what it sees of that. In an app that was built with beta.10 or before, Java serialization of such an entry throws a `NotSerializableException`, reflection on a Java field with its type sees the old entries, and a library that checks an `Any` for `Enum` takes it for something else: the build does not say so.
- On Android, a new store build lets `rememberSaveable` and `SavedStateHandle` restore entries of an enum that an update changes. Call `OverdubApp.start` in `Application.onCreate`. Apps built with beta.10 or earlier cannot save these entries. Even with a new store build, an enum added by an update may lack a class that implements its interfaces and `Serializable`. The update build refuses to save such entries where it can see them.
- When Android restarts a process, the app keeps its form and navigation state across ordinary updates. It starts once without the app's saved values if an update or a withdrawal changes which enums it replaces, their entries, which of them it can restore, or which `Serializable` or `Parcelable` classes it changes. This includes exceptions. The activity can get a non-null `savedInstanceState` with keys missing. Check each value before using it. For AndroidX fragments, keep required arguments to strings and primitive values. Other arguments, pending results and the fragment's saved UI state can be lost. With Navigation 2.6 or newer, a restored `NavHostFragment` starts at the first destination of its graph. With Navigation 2.5 or older, the host can lose its graph and crash. Upgrade Navigation before relying on this. On Android 9 and older, Overdub also clears the state that AndroidX has already copied into active fragments. This depends on the internal layout of Fragment 1.8.9. Fragments stored with `saveBackStack`, fragments with a different internal layout and code that reads values before the activity callback can still restore an incompatible object. Save the entry name for these cases. Changing just the type of a `rememberSaveable` can still crash on restore. Give it a new place, for example inside `key("v2") { … }`.
- For files and `Intent` extras that outlive an update, save an enum entry by name. Java serialization can fail across versions even for an entry both versions have. The shipped app and an update can use different classes, and R8 can rename a class. A direct call such as `bundle.putSerializable("mode", Mode.ONE)` or `intent.putExtra("mode", Mode.ONE)` is still refused for a changed enum.
- Android cannot save an object of a `java.io.Serializable` or `Parcelable` class that an update adds or changes. When the build sees an unsupported value in `rememberSaveable`, a `Saver`, `listSaver`, `mapSaver`, a `SavedStateHandle`, a `Bundle` or an `Intent`, it refuses the update. Save the values of the object one by one, or the name of the entry:

  ```kotlin
  val ModeSaver = Saver<Mode, String>({ it.name }, { Mode.valueOf(it) })

  var mode by rememberSaveable(stateSaver = ModeSaver) { mutableStateOf(Mode.ONE) }
  ```

  The build does not see everything: not a value whose type says nothing, such as an `Any` in `mapOf("mode" to value)` that comes from elsewhere, not one that goes there through a function with a type parameter, such as `fun <T : Any> keep(value: T)`, or through a `var`, a library or a list that the app fills later, and not one that a saver gets from a function such as `Saver(::save, ::restore)` if the update changes only that function. The report warns about changed classes and enums that may be saved or serialized. `getLiveData<Mode>("mode")` of a `SavedStateHandle` is refused even if the app only reads it, because the handle saves what one sets there. On a desktop and an iPhone, Compose keeps these values only in the process, and there is no limit.
- A reference to a function, such as `this::onEvent`, that an update creates is not equal to one that unchanged code of the app creates. If the update changes the function with `bus.add(this::onEvent)` but not the one with `bus.remove(this::onEvent)`, it therefore brings both. That works if they are in the same module and one of them looks for an equal reference: in a function such as `remove…` or `cancelListener`, with `==` or in a `Set` or `Map`. If one of these functions has more references, the functions with the same ones come along as well. Nothing comes along if another module could make such a reference too, because the function is a public one of a library module or the reference is a default value there, or if the app makes one where an update has no part, such as in a constructor, an entry of an enum or code with `keep`. `overdub update` then warns with both places. It does not see a reference that is in a variable first or goes through a function with another name, nor one in another module. There, keep the reference in a `val` of the class from the start, or change both functions in the same update. With `live = true`, a listener that the app has added before the update arrives stays registered.
- On the JVM and Android, an update does not find a function value equal to itself again where Kotlin converts it to a `suspend` function, and the build does not say so. With `val save: () -> Unit` and a bus that takes a `suspend () -> Unit`, `bus.remove(save)` can therefore leave what `bus.add(save)` has added, even where a native build finds it. A native build does not always find it either, for example if `stop` removes two such functions in another order than `start` adds them, and on an iPhone it never does. So keep the converted function in a `val` of the class and pass that to both: `val saveLater: suspend () -> Unit = { save() }`. An update can also add this `val` if it changes both calls. With `live = true`, that works for what the app adds after the update arrives. A reference to a function, such as `::onSave`, is not affected.
- Reflection does not see a field that an update adds, and the build does not say so. The same goes for the fields and methods of a class inside of a function that an update changes. And it still sees the old modifiers, parameter names, `vararg`, `@Throws` and type parameters of the installed app. Java serialization of a class that an update adds or changes throws a `NotSerializableException`, for example in a `Bundle`. The report of the update has a note for each such class that is `java.io.Serializable`, apart from exceptions.
- In a full update (`-Poverdub.full=true`), a constructor that passes on `this` before it has set all fields can crash with a `NullPointerException`, and reflection finds none of the annotations of your classes. The build does not say so.
- An update that compares function objects can get another answer than a native build in rare cases: `A(f) == B(f)` if one `fun interface` extends the other. The build does not say so.
- Reflection sees the annotations of the installed app. If one that the app can read while it runs is new or has changed, such as `@GET` of Retrofit, the update is refused. Annotations for compilers, for example those of Compose, serialization and Dagger, do not count, and neither do yours with `@Retention(AnnotationRetention.BINARY)`. A function with such an annotation can also not go away, because whoever looks for it would still find it.
- An object that an update makes does not know the type in the `<…>` of its superclass. `object : TypeToken<List<Song>>() {}` of Gson or a `TypeReference` of Jackson in a function that an update adds or changes is therefore refused. Keep it in a `val` or a function of its own that does not change, or use `TypeToken.getParameterized(List::class.java, Song::class.java)`. The build only sees this if the superclass asks for the type itself.
- Code outside the module, such as Swift, can still call a constructor that an update changed. Such an object lacks the new fields, and reading one throws an exception that says so.
- On the JVM and Android, the `val` fields of your classes are not `final` in the store build, because an update has to be able to set them. If threads share an object without any synchronization, they lose the guarantee that `final` gives.
- Changed functions run slower than machine code: a calculation 14 to 40 times, a whole screen not at all on an iPhone and twice as slow on the JVM. [Benchmarks](docs/benchmarks.md) has the numbers.
- The Gradle plugin in this checkout selects the compiler plugin for [Kotlin 2.5.0 or 2.4.21](docs/kotlin-versions.md). Beta.8 supports only 2.5.0. Changing the compiler requires a new store build.

App stores have their own rules about downloaded code. Read them before you use this.

## License

[Apache License, Version 2.0](LICENSE). `modules/compiler/src/templates` follows inline functions of the Kotlin standard library and Compose, both under the same license.
