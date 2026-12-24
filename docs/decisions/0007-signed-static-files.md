# ADR 0007: Updates are signed static files, without a server of our own

- **Status:** accepted
- **Date:** 2026-12-23

## Context

Once updates work, they need a way to the devices. The question was whether Overdub needs a server for that, or one that compiles updates, or whether Gradle is enough.

An update runs with all the rights of the app. Whoever can hand one to the app owns it. So the app has to know who made an update, no matter where the file comes from.

## Decision

**Gradle compiles.** It has the source, the libraries and the exact compiler. A server that compiles would need all of that as well, and it would be a machine that can change every app.

**A folder of static files delivers.** `overdub publish` writes it, and any web server or object storage can serve it:

```
<build ID>/latest         name of the current update, empty if there is none
<build ID>/<hash>.ovd     the update; never changes, so it can be cached forever
```

An app asks for the folder of its own build ID. It can never see an update that is not for it.

**The app checks the signature.** `overdub keygen` makes a key pair (ECDSA with P-256 and SHA-256). The private key signs in `overdub publish`, the public one is part of the app, and `Overdub.open` refuses everything else. P-256 is there on every platform without another library: `java.security` on the JVM and Android, the Security framework on iOS and macOS.

**The CLI is for what happens outside of the build:** keys, publishing, withdrawing, looking into an update, hot reload. It builds nothing itself.

## Consequences

- There is nothing to operate, and nothing that knows your users.
- What needs a server is missing: updates for 10 % of the users, statistics, a list of devices. Such a service can be built on top of the same files.
- **An old update stays valid.** Its signature never expires. Whoever controls the web server or the connection can offer an older update for the same build again, but not one of their own. Use HTTPS. Protection against that needs a counter in the signed part and a place in the app that remembers it.
- Whoever loses the private key cannot send updates to released apps any more. Whoever has it can change all of them.
- The app still downloads and stores updates itself, and there is no automatic way back after a crash. That is the next step before Overdub can be used in production.
