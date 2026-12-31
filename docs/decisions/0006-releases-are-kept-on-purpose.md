# ADR 0006: Releases are kept on purpose, and a build is known by its content

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-31. A release keeps the commit that it was built from.
- **Changed:** 2026-12-27. The CLI and Gradle share the same location for kept releases.
- **Changed:** 2026-12-24. The ID of a build covers its libraries, Java sources and resources as well.
- **Changed:** 2026-12-26 by [ADR 0015](0015-universal-updates.md) for apps that opt into universal updates.

## Context

An update can only be built with the manifest of the build that is in the store. In the prototype every normal build wrote that file to `overdub/<release>/`, into the source tree. One build after the release was enough to overwrite it. Then the updates belonged to a build that nobody had, and every app refused them.

A build was also known by the names of its functions only. Two builds with the same functions but other content counted as the same, so an update could end up in an app that it was not made for.

## Decision

- A normal build writes its manifest to `build/`, like everything else that a build makes.
- `overdub release` runs `./gradlew overdubRelease`, which copies it to `overdub/<release>/`. You run it for the build that goes to the store and commit the result. It refuses to replace the manifest of **another** build of the same release.
- `<target>.commit` has the commit of that build, if nothing else was uncommitted. `overdub update` compares the parts of the app that no update can change with it. Making the same build again does not change this file, because the store still has the first one. The file is no part of the ID.
- The ID of a build is a hash of **everything an update relies on**: entry points, classes and their fields, start values, texts, the code of every function, and the versions of Kotlin and Overdub. It also covers **what else is in the app**, one line each in `<target>.libraries`: libraries with their version, other modules, Java sources and resources with their content. Servers and apps go only by the ID, so two releases that differ only there must not take each other's updates. An app takes only updates for its own ID.

`overdub update` clears the previous selection before building. It records relative paths and content digests in `build/overdub/publish.txt` only after a successful run. This lets `publish` pick the exact files or preview archives without a glob. A check or failed update leaves no selection. Explicit files remain useful when several machines build a release.

## Consequences

- Forgetting `overdubRelease` means that this release cannot get updates. If the source is unchanged and the build is reproducible, building it again gives the same manifest.
- The manifest grows with the app and is stored in Git once per release and target.
- Nothing stops you from running `overdubRelease` for a build that you do not ship afterwards. The CI job that makes the release is the right place for it.
