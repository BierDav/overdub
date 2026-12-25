# Changelog

Until 1.0 every version can break the format of updates and manifests: build the app and its updates with the same version of Overdub.

## Unreleased

### Added

- **Use Overdub without a checkout:** from version 0.1.0 on, the plugin and the libraries are made for Maven Central, and every GitHub release has them as a Maven repository in a ZIP file, next to the command line tool.
- **Images, fonts and files in updates:** an update brings the new and changed files of Compose resources, not only texts, and native code shows them as well. Going back shows the old ones again. Hot reload shows a changed image, too. What an update cannot do right is refused with the name of the file, for example `Res.getUri` of a changed file. See [what we tried on Android and iOS](docs/testing.md#images-and-fonts).
- **An optional deployment server** in [`server`](server/README.md): gives an update to more and more devices, pauses by itself if it crashes or a signal of the app gets worse, takes it back, and shows all of it on the web and on the desktop. It sends a message to Slack, Mattermost, Discord, Matrix or your own program when a rollout has paused by itself or waits for approval. Whoever can push to the repository manages the app.
- `overdub publish --server` sends one rollout for all builds. It takes several updates now, also with `--to`.
- `Updates.download` returns whether an update waits for the next start, and can name `groups`. `Updates.signal` counts what matters to you. Both are only sent to a server that asks for them.
- Crash reports name the interpreted functions, and leave out messages.
- **Updates that do not work go away by themselves:** `Updates` downloads and stores updates in the app, and goes back to the last one that worked if one crashes or hangs.
- **Old updates cannot be offered again:** every signed update has a number that grows.
- **`overdub update`** builds the updates for every release that you keep and every target that the computer can build, and says which of them need a store release and why. `overdub publish` takes all of them as one rollout.
- **A check for pull requests:** `uses: BierDav/overdub/check@v0.1.0` in GitHub Actions, or `overdub update --check`, says whether a change can go out as an update.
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
- **Changes in other modules were lost without a word:** an update contains only the module with the plugin, but the build succeeded when another module had changed as well. It is refused now and names the module, also if your app uses it only through another module. The same goes for the versions of their libraries.
- An Android app that consists of several modules could not be built with Overdub: Gradle did not know in which form to compare them.
- An iOS app with a native view of its own, such as `class Dot : UIView(…)`, could not be built with Overdub.
- The sample did not start on iOS 27, which requires apps to use scenes.
- About a dozen differences between interpreted and native code, found by Kotlin's tests. Among them: suspend functions that return a value class or `Nothing`, `fun interface` with a value class, empty `vararg` of unsigned numbers, nested arrays, and methods that appeared twice in a generated class.
- A normal build no longer prints a warning, so projects with `allWarningsAsErrors` can use Overdub.
- An iOS app that implements a delegate, such as `UIApplicationDelegateProtocol`, linked classes that it never uses. With one of a newer iOS it would not start on an older one.
- Damaged update files are refused with a message instead of a crash.
- Compiling several targets at the same time in one Gradle daemon could mix them up.
