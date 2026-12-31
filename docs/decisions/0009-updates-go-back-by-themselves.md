# ADR 0009: The app keeps its updates and goes back by itself

- **Status:** accepted
- **Date:** 2026-12-24
- **Changed:** 2026-12-27. The generated app can start a background check and Compose can confirm startup. 2026-12-31. Several processes share the folder.

## Context

An update that crashes the app at its start is the worst thing Overdub can do: the app never gets far enough to load a better one, and its user can only delete it. [ADR 0007](0007-signed-static-files.md) had left two gaps that need a place in the app that remembers something: this one, and old updates that somebody offers again.

Nobody can tell from inside whether an update is good. What can be known is whether the app **said that it works**, whether an **exception** ended it, and whether it ended **without a word**: a hang that the system or the user stopped, a crash outside of Kotlin, or just someone who closed the app quickly.

## Decision

`Updates` in `overdub-runtime` stores updates, counts starts, goes back and downloads.

**The app notes a start before it installs the update, and takes the note back in `worked()`.** The app calls that when its UI has been there for a moment. If the note cannot be written, the update does not run. So a crash of any kind is known at the next start, without help from the code that crashed.

**How often it may go wrong** depends on what is known:

| The update | is gone after |
| --- | --- |
| has never worked | one exception that nobody caught, or two starts without `worked()` |
| has worked before | three runs in a row that ended in one of these ways |

One exception is enough for a new update, because its users should not see a second one. A start without a word is weaker evidence. An update that has worked for days gets more patience, because the reason may be something else.

**Back means the last update that worked,** or the shipped app if there is none. The bad update never comes back. Whoever wants to try it again publishes it again.

**Every signed update has a number that grows,** the time of `overdub publish`, and it is part of what is signed. The app remembers the highest one and takes nothing older. `overdub withdraw` publishes an update without content and needs the key now. Before, an empty file `latest` was enough, so whoever controlled the web server could still bring back the oldest version of all. ADR 0007 had the old format and the empty `latest`, and says so now.

**The app downloads through `Updates` as well.** Going back only works if the app does not fetch the bad update again at the next start, so both belong together. It is one request for `latest` and one for the file. When to ask is up to the app.

**A process may start without a UI,** for example when Android delivers a push message, or iOS a silent one. It never calls `worked()`, and a few of them would condemn a good update. Such apps say so with `withUi = false`, and call `opened()` when the UI starts. Exceptions count in any case.

**Several processes may share the folder.** Android runs a service in a process of its own if the manifest says so, and somebody can open a desktop app twice. They all call `start`. A file with three locks keeps them apart. The system takes a lock back when its process ends, however that happens.

- *Change:* whoever changes the files holds it for a moment and reads them again first. Nobody waits longer than a second. A process that the system has frozen must not stop the app, so after that it goes on without.
- *Trial:* a start holds it until `worked()`. As long as it is taken, the last start in the memory is not a failed one, because it may still work. This holds for one start only: if a third one begins within the same few seconds, the first two can count as failed.
- *Alive:* every process shares it until its end. The files of older updates are only deleted by a start that is alone, because Android reads a font when it is drawn.

Each process counts only its own run. The memory also says how often the update has worked. So a process sees that another one has started to count again, and a late crash does not bring back the bad runs from before that.

What a process says about its update counts only while that is still the current one. A new process does not wait for the old ones: it takes the next update at once, so two versions can run next to each other for a while. A service that runs for weeks would otherwise keep a repair away. If the files belong to a newer version of the app by now, an old process leaves them alone.

On Android, a process with a colon in its name is not the one with the UI, so its starts do not count, even without `withUi = false`. iOS has one process for each app and gets none of this: the system ends an app that is suspended while it holds a lock in a shared folder.

**The generated shortcuts use the same lifecycle.** `OverdubApp.start` installs first. Only the first call schedules a background download, so a repair can arrive even if composition fails. `OverdubApp.UpdateEffect` calls `opened()` and waits five seconds in composition before calling `worked()`. Leaving composition cancels the wait. Apps with their own health check or scheduling can still call `Updates` directly.

## Consequences

- **The user sees one crash,** or two starts that hang, before the app is back. Going back within the same start is not possible: the process is gone, or it does not react.
- **An app that never calls `worked()` loses every update** after two starts. That is noticed in the first test, and the other way round it would never be noticed.
- A crash after `worked()` counts on Android and iOS. On the desktop it does not, because there an exception may end only its thread.
- A good update can be lost, for example to someone who closes the app within its first seconds, twice for a new update and three times for one that has worked. They get the next one.
- The app can hang before its UI in a process that was started with `withUi = false`. That is not noticed.
- The code that calls `Updates` can be changed by an update like any other. An update without the call of `download` gets no successor.
- At the first download, the app does not know which updates existed before. A server can still offer an old one then.
- Files are written without waiting for the disk. After a power failure the memory may be damaged. Then the app runs as shipped and downloads again.
