# ADR 0010: An optional server for rollouts, without the key

- **Status:** accepted
- **Date:** 2026-12-24
- **Changed:** 2026-12-28. A server can have a key of its own for the tracks of branches ([ADR 0019](0019-tracks-for-branches.md)). It never gets the key of Main.

## Context

A folder of static files gives an update to everybody at once ([ADR 0007](0007-signed-static-files.md)). Whoever has many users wants to begin with a few, see how the update does, and stop it. That needs something that decides for each device and that listens. [The proposal](../proposals/rollouts.md) has the cases and the protocol.

## Decision

**The server is optional, and the app does not know which of both it talks to.** The same address works for a folder and for the server. The app only says something about itself after the server has asked.

**The server never gets the key of Main.** It chooses among files that `overdub publish` has signed. To take an update back it needs a file with a higher number, so `publish` signs that one, too. Its number has a mark: an app that takes it forgets the update before it, so it cannot return to what was taken back.

**A rollout pauses by itself, but only people take it back.** Reports come from devices that nobody has checked. False ones can pause a rollout, and many healthy ones can hide that it crashes. They can never take an update away, nor bring one.

**Whoever can push to the repository manages the app.** The server has no roles or invitations. It asks GitHub or Gitea with the account that is linked at the sign-in provider (OpenID Connect).

**It is a Gradle build of its own** in `server/`, so that nobody who builds Overdub or an app needs it. Server, web console and desktop console are Kotlin. The desktop console gets its own updates through Overdub. The web console cannot: Overdub does not support WebAssembly.

## Consequences

- Whoever controls the server can take an update back, or keep it away from devices, but not run code of their own. `--no-undo` takes the first of these away.
- The server knows a random ID for each installation, its build, its groups and the traces of its crashes, without messages. It does not store addresses of the network. A reverse proxy in front of it may.
- Somebody can make up devices. They pause a rollout, or make its numbers look better than they are. The proxy in front of the server should limit check-ins and requests for the list of tracks. Devices that were away for half a year are forgotten, and a rollout keeps at most 1,000 crash reports.
- `overdub withdraw --server` needs the key, but skips the steps and their approval, and nobody can take it back in the console. So whoever has the key and a token can take all updates away from everybody at once. They can bring no code that way: the server compares the file with the shipped app byte by byte.
- A withdrawal is an end. No device of its builds gets anything older after it, and one that runs something older gets it before anything newer. That goes also for the way back of an update that somebody has taken back, because the same key has signed both.
- The server compares updates as the apps do: first the key, then the number. Each rollout remembers since when the app has had its key. So nothing of an earlier key can stop or hide something of the current one, whatever number it has. At first the server compared only the numbers, and each thing that a thief could leave in the database needed a rule of its own.
- The server takes no number that is more than a day ahead, also not of an APK, and none with a flag that apps do not know. Otherwise nothing of the same key could follow. If an earlier version has taken one, nobody gets it and it blocks nothing, but the owner still sees it in the console.
- Whoever has the key and a token can make up as many builds, rollouts and tokens as they like. So one button revokes all tokens, every query has a limit, which a test checks, and the timer looks at each rollout in a transaction of its own. An app has at most 100 channels of APKs for each key, a rollout at most 1,000 names of signals besides those in its plan, and the name of an update at most 200 characters.
- Uploads wait for each other. Whoever revokes a token ends those that still wait, so nobody can keep the owner away with many of them.
- Taking back an update brings the shipped app back, unless the one before was passed with `--before`. The server has no key to sign another way back later, so `publish` says so.
- The server sends messages to an address that somebody has entered who can push to a repository. So it only calls public addresses with `https`, checks them again when it connects, and follows no redirect. Its owner can allow single addresses of their own network. The addresses are not encrypted in the database: if the secret for that changed, nobody would hear any more that a rollout has stopped.
- One process runs the steps. Several at the same time do no harm, because every change of state is conditional, and the database allows one unfinished rollout of updates and one of each APK channel per app.
