# Architecture Decision Records (ADRs)

Durable decisions that shape Overdub, each with its reasons. When you add or supersede one, update this index and [docs/architecture/primitives.yaml](../architecture/primitives.yaml) in the same PR. `python3 scripts/check-docs.py` compares them.

| ADR | Title | Status | Date |
| --- | --- | --- | --- |
| [0001](0001-interpret-updates-on-the-apps-heap.md) | Updates are interpreted on the app's own heap | accepted | 2026-12-23 |
| [0002](0002-one-folder-per-module.md) | One folder per published module | accepted | 2026-12-23 |
| [0003](0003-packages-instead-of-a-function-list.md) | Library packages instead of a list of functions | accepted | 2026-12-23 |
| [0004](0004-kotlins-own-tests.md) | Kotlin's own tests decide whether the interpreter is right | accepted | 2026-12-23 |
| [0005](0005-ktfmt-and-detekt.md) | ktfmt formats, detekt checks, and the baseline only shrinks | accepted | 2026-12-23 |
| [0006](0006-releases-are-kept-on-purpose.md) | Releases are kept on purpose, and a build is known by its content | accepted | 2026-12-23 |
| [0007](0007-signed-static-files.md) | Updates are signed static files, without a server of our own | accepted | 2026-12-23 |
| [0008](0008-hot-reload-sends-updates.md) | Hot reload sends updates to the running app | accepted | 2026-12-23 |
| [0009](0009-updates-go-back-by-themselves.md) | The app keeps its updates and goes back by itself | accepted | 2026-12-24 |
| [0010](0010-optional-deployment-server.md) | An optional server for rollouts, without the key | accepted | 2026-12-24 |
| [0011](0011-modules-are-compiled-apart-and-linked-in-the-build.md) | Modules are compiled apart and linked in the build | accepted | 2026-12-24 |
| [0012](0012-files-through-composes-own-reader.md) | Compose reads the files of an update through its own reader | accepted | 2026-12-24 |
| [0013](0013-hot-reload-over-iroh.md) | Hot reload finds the computer by its key, over iroh | accepted | 2026-12-25 |
| [0014](0014-dotkt.md) | DotKt runs the same updates on the CLR | accepted | 2026-12-25 |
| [0015](0015-universal-updates.md) | One signed index for compatible builds | accepted | 2026-12-26 |
| [0016](0016-link-for-the-installed-build.md) | Link for the installed build | accepted | 2026-12-26 |
| [0017](0017-android-development-builds.md) | Development apps can replace their Android package | accepted | 2026-12-27 |
| [0018](0018-agent-sessions.md) | Agents observe the app and drive separate scenes | accepted | 2026-12-28 |
| [0019](0019-tracks-for-branches.md) | Branches are tracks in the release app | accepted | 2026-12-28 |
| [0020](0020-format-6.md) | Format 6 drops dead objects, keeps `@Volatile` and names lines | accepted | 2026-12-31 |
| [0021](0021-one-cache-for-ci.md) | CI shares one small cache and answers in five minutes | accepted | 2026-12-31 |
| [0022](0022-windows-of-other-toolkits.md) | The controls support window toolkits by themselves | accepted | 2026-12-31 |
| [0023](0023-trusted-keys-in-order.md) | An app trusts several keys, and a later one ends those before it | accepted | 2026-12-31 |
| [0024](0024-another-version-of-the-plugin.md) | A fixed plugin can update apps that are already in the store | accepted | 2026-12-31 |
| [0025](0025-status-icons-follow-the-bar.md) | The status icons follow the bar, not the app | accepted | 2026-12-31 |
| [0026](0026-keep-the-key.md) | The server keeps the signing keys, but cannot open them | accepted | 2026-12-31 |
