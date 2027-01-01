# ADR 0009: The app keeps its updates and goes back by itself

- **Status:** accepted
- **Date:** 2026-12-24
- **Changed:** 2026-12-31. A start without a UI is no longer an argument. `worked()`, `opened()` and `download()` are now `confirm()`, `uiStarted()` and `check()`. Several processes share the folder.
- **Changed:** 2026-12-27. The generated app can start a background check and Compose can confirm startup.

## Context

An update that crashes the app at its start is the worst thing Overdub can do: the app never gets far enough to load a better one, and its user can only delete it. [ADR 0007](0007-signed-static-files.md) had left two gaps that need a place in the app that remembers something: this one, and old updates that somebody offers again.

Nobody can tell from inside whether an update is good. What can be known is whether the app **said that it works**, whether an **exception** ended it, and whether it ended **without a word**: a hang that the system or the user stopped, a crash outside of Kotlin, or just someone who closed the app quickly.

## Decision

`Updates` in `overdub-runtime` stores updates, counts starts, goes back and downloads.

**The app notes a start before it installs the update, and takes the note back in `confirm()`.** The app calls that when its UI has been there for a moment. If the note cannot be written, the update does not run. So a crash of any kind is known at the next start, without help from the code that crashed.

**How often it may go wrong** depends on what is known:

| The update | is gone after |
| --- | --- |
| has never worked | one exception that nobody caught, or two starts without `confirm()` |
| has worked before | three runs in a row that ended in one of these ways |

One exception is enough for a new update, because its users should not see a second one. A start without a word is weaker evidence. An update that has worked for days gets more patience, because the reason may be something else.

**Back means the last update that worked,** or the shipped app if there is none. The bad update never comes back. Whoever wants to try it again publishes it again.

**Every signed update has a number that grows,** the time of `overdub publish`, and it is part of what is signed. The app remembers the highest one and takes nothing older. `overdub withdraw` publishes an update without content and needs the key now. Before, an empty file `latest` was enough, so whoever controlled the web server could still bring back the oldest version of all. ADR 0007 had the old format and the empty `latest`, and says so now.

**The app downloads through `Updates` as well.** Going back only works if the app does not fetch the bad update again at the next start, so both belong together. It is one request for `latest` and one for the file. When to ask is up to the app.

**A process may start without a UI,** for example when Android delivers a push message, or iOS a silent one. It never calls `confirm()`, and a few of them would condemn a good update. Until beta.8 the app had to say so with an argument. Its default was wrong for nearly every app on a phone, and nobody noticed before users lost updates.

Now a start counts as a bad run at first. On phones the app takes that back as soon as the main thread has come through the start, and counts again when the UI starts. So a hang while the app starts is known, one while the UI is drawn is known, and a push message leaves no trace. On the desktop a process has a UI from the start, so the first count stays. Exceptions count in any case.

**Several processes may share the folder.** Android runs a service in a process of its own if the manifest says so, and somebody can open a desktop app twice. They all call `start`. A file with three locks keeps them apart. The system takes a lock back when its process ends, however that happens.

- *Change:* whoever changes the files holds it for a moment and reads them again first. Nobody waits longer than a second. A process that the system has frozen must not stop the app, so after that it goes on without. Then it changes nothing, because the frozen process could write over it later, and a start runs the app as shipped.
- *Trial:* a start holds it until `confirm()`, or without a UI until the main thread has come through the start. As long as it is taken, the last start in the memory is not a failed one, because it may still work. This holds for one start only: if a third one begins within the same few seconds, the first two can count as failed.
- *Alive:* every process shares it until its end. The files of older updates are only deleted by a start that is alone, because Android reads a font when it is drawn.

Each process counts only its own run. The memory also says how often the update has worked. So a process sees that another one has started to count again, and a late crash does not bring back the bad runs from before that.

What a process says about its update counts only while that is still the current one. A new process does not wait for the old ones: it takes the next update at once, so two versions can run next to each other for a while. A service that runs for weeks would otherwise keep a repair away. If the files belong to a newer version of the app by now, an old process leaves them alone.

An Android process for push messages needs nothing special: it is a start without a UI. iOS has one process for each app and gets none of this: the system ends an app that is suspended while it holds a lock in a shared folder.

If `confirm()` cannot be written down, because another process has the lock or the disk is full, the next check does it again.

**Android restores the app's values only when the two versions agree on their classes.** An enum entry can be a native object in the shipped app and an interpreted object in an update. The update records the names of the enums, their entries, the enums whose initializers survived linking, and the changed `Serializable` and `Parcelable` classes. Even an exception can be serialized. The activity saves a marker made from these names. An enum declaration without a linked initializer cannot restore an entry, and the marker must reflect that. Static indices may differ.

When the marker changes, Overdub removes the app's saved values while keeping Android's view hierarchy. For AndroidX fragments it keeps the back stack, fragment identities and simple arguments, and removes the saved UI values and pending results. A navigation host needs its graph ID to start again. Overdub keeps that ID and removes the old child destinations with the controller state. Otherwise the fragment can show the previous destination with no graph. A non-null bundle can lack keys the activity expects. Through Android 12, reading one value can unpack the whole bundle. If an entry fails to load, Overdub processes what Android managed to read, including a registry the activity already holds. File contents and intent extras are outside this mechanism. Save names there because either version can lack the class the other one wrote.

We looked at two other ways. Dropping the state after every update is what Android does: `forceStopPackage` removes all activities with their state when a new version of an app is installed, and we have seen it on Android 17. But an update comes more often and nobody asks for it, so people would lose a form for a changed text. Taking only the unreadable objects out of the state needs to know how each library stores its own.

The process sees the state in `onActivityPreCreated`. That needs `start` in `Application.onCreate`, before the first activity. On Android 9 and older, which do not have it, it is `onActivityCreated`. By then AndroidX has consumed the manager bundle and copied the saved view state into its active fragments. When the marker differs, Overdub cleans the fragments' own bundles and drops those copies before the manager calls the fragments' `onCreate`. It leaves an empty instance state so a restored parent knows that its children already exist. Fragments set aside by `saveBackStack` are inactive and may still hold incompatible objects. The runtime looks up the fields of Fragment 1.8.9 by reflection, with R8 rules for their names. An app without fragments needs no AndroidX dependency. This cannot protect values read before the callback or a different internal layout.

**The generated shortcuts use the same lifecycle.** `OverdubApp.start` installs first. Only the first call schedules a background check, so a repair can arrive even if composition fails. `OverdubApp.UpdateEffect` calls `uiStarted()` while the UI is composed, not in an effect: that would only run after the whole UI was drawn, which never happens if it hangs. After five seconds in composition it calls `confirm()`. Leaving composition cancels the wait. After the first confirmation of an update the app checks once more, because a deployment server waits for it.

**What the owner has ended does not come back.** An update of `overdub withdraw` has no content, and one with which a server takes something back has a flag. An update of a later key ends those of the earlier ones. The app writes the number of such an update down when it arrives. From then on nothing older runs, also if a newer update was here first, replaces it before the next start or is damaged.

**Everything that happens is an event.** A check returns one, and the app gets all of them for its logs. There is no last problem to ask for, because a later one would hide it. Two checks at the same time are one: the second waits and has the same result.

## Consequences

- **The user sees one crash,** or two starts that hang, before the app is back. Going back within the same start is not possible: the process is gone, or it does not react.
- **An app that never calls `confirm()`** loses every update after two starts on the desktop. On phones it keeps them as long as it does not call `uiStarted()` either, but cannot go back to one, and a deployment server never sees it work. The app prints a reminder after 30 seconds, also without an update. It is no event, because a process without a UI may be right.
- A crash after `confirm()` counts on Android, iOS and in native apps for macOS. On the JVM of a desktop it does not, because there an exception may end only its thread.
- A good update can be lost, for example to someone who closes the app within its first seconds, twice for a new update and three times for one that has worked. They get the next one.
- A phone app can hang between its start and its UI, for example in `Activity.onCreate`. That is not noticed.
- The runtime is no Android library. It finds the main thread of Android by reflection.
- The code that calls `Updates` can be changed by an update like any other. An update without the call of `start` gets no successor.
- At the first download, the app does not know which updates existed before. A server can still offer an old one then.
- Files are written without waiting for the disk. After a power failure the memory may be damaged. Then the app runs as shipped and downloads again.
