# ADR 0006: Releases are kept on purpose, and a build is known by its content

- **Status:** accepted
- **Date:** 2026-12-23

## Context

An update can only be built with the manifest of the build that is in the store. In the prototype every normal build wrote that file to `overdub/<release>/`, into the source tree. One build after the release was enough to overwrite it. Then the updates belonged to a build that nobody had, and every app refused them.

A build was also known by the names of its functions only. Two builds with the same functions but other content counted as the same, so an update could end up in an app that it was not made for.

## Decision

- A normal build writes its manifest to `build/`, like everything else that a build makes.
- `./gradlew overdubRelease` copies it to `overdub/<release>/`. You run it for the build that goes to the store and commit the result. It refuses to replace the manifest of **another** build of the same release, or of one with other libraries.
- The ID of a build is a hash of **everything an update relies on**: entry points, classes and their fields, start values, texts, the code of every function, and the versions of Kotlin and Overdub. An app takes only updates for its own ID.

## Consequences

- Forgetting `overdubRelease` means that this release cannot get updates. If the source is unchanged and the build is reproducible, building it again gives the same manifest.
- The manifest grows with the app and is stored in Git once per release and target.
- Nothing stops you from running `overdubRelease` for a build that you do not ship afterwards. The CI job that makes the release is the right place for it.
