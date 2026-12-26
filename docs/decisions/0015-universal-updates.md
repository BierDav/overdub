# ADR 0015: One signed index for compatible builds

- **Status:** accepted
- **Date:** 2026-12-26
- **Changed:** 2026-12-26 by [ADR 0016](0016-link-for-the-installed-build.md) for the default compilation format, compatibility and delivery.

## Context

Two developers can have different code installed on their phones. A PR preview and a running dev host should both be able to give them one version to try. Compiling for every phone requires collecting its manifests, keeping a build machine available and repeating work on every edit.

An ordinary update contains the numbers of native calls from one build. Even replacing the entire module still needs the right native calls, object layouts and code that stays native. Sending a different build the same bytes unchecked could call the wrong function.

## Decision

An app can opt in when it is built. It still has its exact build ID. It also has a **family** ID shared by compatible builds, an inventory of the bodies in its replaceable entries and a dictionary from native symbols to local call numbers.

The family covers the app module path and target, compiler, libraries, other module builds, entry signatures and positions, layouts, resources, initializers, Compose slot metadata and code that cannot be replaced. The bodies of replaceable functions in the app module can differ. The app must have a native entry for every symbol the selected code calls. A missing symbol refuses the update.

The compiler uses one reference build and the ordinary checks for a patch. It also emits the replaceable bodies that match the reference, because they may differ on the other phone. Calls to these functions go through the app. A body called directly by interpreted code or used by an interpreted class or initializer always travels with the common code.

The OVU1 archive has an index followed by the update in pieces. The index names the family, each piece's SHA-256 and length, the entry and source hash of each optional body, and the places to resolve native symbols. The code, classes and resource records use the ordinary bytecode format. Shared tables, dependencies and the changed files of resources are required. The device leaves matching entries native, keeps internal function numbers stable and resolves native calls before installation.

For static delivery the publisher writes immutable pieces first, then signs the index and its increasing number, then replaces `latest`. The app checks the signature before asking for pieces. It checks every piece when loading it, even from disk, and keeps those needed for rollback. A live dev connection authenticates the host by its iroh key and keeps pieces only in memory. An edit during transfer can retire a piece. The client asks again without acknowledging that revision.

## Consequences

- A phone built after publication can use an existing artifact. No device sends its manifest or source code. An ordinary static web server is sufficient.
- Compatibility is deliberately conservative. An extra entry, a different dependency or a different installed build of another instrumented module can require another family. Each target still needs its own build.
- Opting in costs space in the app and larger archives on the publisher. A first download includes the shared tables, and fetching many small pieces can cost more round trips than a conventional patch.
- The deployment server's rollout protocol currently serves a single signed file. Universal updates use static hosting or hot reload. Production keeps signature verification, next-start activation, withdrawal and rollback. Unsigned live previews belong only in debug builds.
