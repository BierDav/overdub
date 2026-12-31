# ADR 0007: Updates are signed static files, without a server of our own

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-24 by [ADR 0009](0009-updates-go-back-by-themselves.md): updates have a number, and the app stores them and goes back by itself. And by [ADR 0010](0010-optional-deployment-server.md): there is an optional server for rollouts.
- **Changed:** 2026-12-31 by [ADR 0023](0023-trusted-keys-in-order.md): an app trusts several keys in order.
- **Changed:** 2026-12-26 by [ADR 0015](0015-universal-updates.md) for apps that opt into universal updates.

## Context

Once updates work, they need a way to the devices. The question was whether Overdub needs a server for that, or one that compiles updates, or whether Gradle is enough.

An update runs with all the rights of the app. Whoever can hand one to the app owns it. So the app has to know who made an update, no matter where the file comes from.

## Decision

**Gradle compiles.** It has the source, the libraries and the exact compiler. A server that compiles would need all of that as well, and it would be a machine that can change every app.

**A folder of static files delivers.** `overdub publish` writes it, and any web server or object storage can serve it:

```
<build ID>/latest         name of the current update
<build ID>/<hash>.ovd     the update; never changes, so it can be cached forever
```

An app asks for the folder of its own build ID. It can never see an update that is not for it.

**The app checks the signature.** `overdub keygen` makes a key pair (ECDSA with P-256 and SHA-256). The private key signs in `overdub publish`, the public one is part of the app, and `Overdub.open` refuses everything else. P-256 is there on every platform without another library: `java.security` on the JVM and Android, the Security framework on iOS and macOS.

**The CLI is for what happens outside of the build:** keys, publishing, withdrawing, looking into an update, hot reload. It builds nothing itself.

**Apps in the store keep asking the same way.** These paths and answers have to work for as long as anybody uses such an app: `<build>/current.ovd`, `<build>/latest`, `<family>/latest`, the files they name, and `check-in 1`. A later server can offer more behind it, such as `check-in 1 2`. Object storage may say 403 instead of 404 for a file that is not there.

**The connection is private.** A deployment server gets the ID of the installation and the traces of its crashes, so an app asks only over `https`. It takes at most 64 MB, because whoever controls the server could otherwise end the app at every start.

## Consequences

- There is nothing to operate, and nothing that knows your users.
- What needs a server is missing: updates for 10 % of the users, statistics, a list of devices. [ADR 0010](0010-optional-deployment-server.md) adds it on top of the same files, for those who want it.
- **An old update stays valid, but only for an app that has never seen a newer one.** Its signature never expires. The signed part contains a number that grows, and the app remembers the highest one. So whoever controls the web server can offer an old update only to an app that has just been installed, and never one of their own. They can also keep new ones away. Use HTTPS.
- Whoever loses the private key cannot send updates to released apps any more. Whoever has it can change all of them.
- To take an update back, `overdub withdraw` publishes a signed update without content. That needs the key: whoever only controls the web server cannot do it.
