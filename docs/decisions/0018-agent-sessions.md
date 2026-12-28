# ADR 0018: Agents observe the app and drive separate scenes

- **Status:** accepted
- **Date:** 2026-12-28

## Context

A developer may be using the phone while agents check several changes. A hidden activity can lose its frame clock. The operating system can suspend the entire process. Forcing it to stay active would change the background behavior under investigation. A later update poll by another copy of the same build cannot prove which UI drew.

## Decision

An optional process observer reports installation separately from drawing. It makes a second, app-initiated connection to the [checkout's iroh endpoint](0013-hot-reload-over-iroh.md) using `overdub/tools/1`. A one-use code admits an observer. The developer can revoke it. Existing update and APK clients continue on `overdub/dev/1`. Only opted-in clients ask for revision tags. Local CLI calls use an authenticated loopback socket with a private per-checkout descriptor.

Run each interactive Compose fixture in a windowless JVM with its own lifetime, data directory and single writer. A scene pins the base and selected update, drives its frame clock and uses the existing loader and [hot reloader](0008-hot-reload-sends-updates.md). The active module and reload bookkeeping are process-wide.

## Consequences

One checkout can serve many independent scenes of the same build. Several agents may read one app. Agents still need a device to check native behavior. A virtual display would need another UI lifecycle and would share the app's data and permissions. It supplies neither process isolation nor a reliable view of a suspended screen.

The desktop dependency is optional. No device input, installer interface or arbitrary command execution is available over the observer protocol. The app and its preview source remain trusted. [Agent tools](../agent-tools.md) describes the limits and the control file.
