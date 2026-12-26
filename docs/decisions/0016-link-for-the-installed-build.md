# ADR 0016: Link for the installed build

- **Status:** accepted
- **Date:** 2026-12-26

## Context

The [first universal format](0015-universal-updates.md) made every phone carry its inventory and fetch an index and pieces. We know the builds in production before publishing, and the rollout server already knows how to send a single signed update. A coworker may have a dev build we have never seen.

## Decision

Compile an OVU2 archive by default for a regular Gradle app update. Keep the special full swap separate. A family describes a compatible target and its native constraints. Keep the exact build ID for installation, storage, rollout and rollback. Embed the family and inventory fingerprint in a release. Include the inventory itself by default for hot reload.

The archive contains replaceable bodies, content hashes, entry symbols, native call sites and references to interpreted functions and constants. Resolve entries and calls by signature against the receiving build. Keep matching bodies native unless interpreted code depends on them. A final Kotlin call with a body in the archive can become a direct interpreted call if its native entry is absent. A required native symbol with no implementation stops linking. The family pins the order of other installed modules, bridge contracts, initializers, Compose slots, resources and toolchain. Independent literal fields can move because access goes through named thunks. A JVM version label may differ when the compile and runtime artifact is the same single JAR and its bytes match.

Use the same linker in three places.

- The CLI reuses an archive for compatible releases within an update run. It can compile against another reference when linking fails. It compacts function and literal tables before signing each exact OVD1 file. The rollout server and its undo files use this path.
- A dev host links for a known build on first request and discards the cache on the next save. Only trusted manifests on the host can add cache entries. Other dev builds receive the index over the pinned connection and resolve it locally.
- A static preview serves a signed index and immutable pieces. An external inventory is useful only if it matches the fingerprint compiled into the app. A later build can add its inventory without a new publication. An exact static file takes priority. The client can revalidate it with an ETag.

## Consequences

Users keep the same optional APIs and own all UI. Signed releases retain next-start activation, replay protection, offline startup and rollback. A static preview may need extra requests. Use separate URLs for independent feeds. Exact updates need no inventory download. A full rebuild is required to move from the experimental OVU1 manifest and format. No delivery mode supplies missing platform capabilities.
