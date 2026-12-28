# ADR 0017: Development apps can replace their Android package

- **Status:** accepted
- **Date:** 2026-12-27
- **Changed:** 2026-12-27. The development app can request Shizuku access itself.
- **Changed:** 2026-12-28. Release builds can use the feed as well, with one common version code ([ADR 0019](0019-tracks-for-branches.md)).

## Context

A preview can need an entry or a permission that the installed app lacks. The linker reports this as `REQUIRES_NEW_BUILD`. Testers still need to find the correct APK, install it, and trust its origin. A preview runs with all the permissions of the app. Giving the app Shizuku access would share that access with preview code.

## Decision

An optional Android application plugin adds an updater only to the debug build type. Its installed manifest pins a publisher key, an APK feed and an install policy. A preview can trigger a check. Selecting a different preview host cannot select another APK feed. The app decides when it is safe for Android to stop it.

Each package and channel has its own `latest`. One ordinary Overdub signature covers the publication number and a versioned APK descriptor with the hash, size, signer and device requirements. Static hosting and iroh serve the same bytes. The rollout server offers the same descriptor through its existing steps and groups. It records adoption after the replacement starts. A separate device ID keeps APK reports independent from patch reports.

The client checks the installed package, the signed descriptor and the downloaded archive. Android enforces its own update rules. Only a higher version code and the same signing certificate qualify, or an equal one for the release builds of ADR 0019. One complete APK is supported. A change to the signing key or a split installation needs separate distribution.

An optional Android library adds a Shizuku provider and a user service to the development APK. The application asks for permission after the user chooses Shizuku. A running service with an existing grant can install a verified upgrade directly. The user service receives a read-only file descriptor and runs a fixed package installation command. Before handing over the APK, the app checks that it is still safe to stop. If Shizuku is unavailable the app uses the normal Android installation flow.

Beta.4 used a separate installer to isolate privileges from previews. Maintaining an extra signed app and pairing it on every device made development setup harder. The in-app option instead requires trust in everything that can run in the development process.

## Consequences

The initial APK needs to reach each device once. Android or Shizuku may require setup and authorization. Ordinary development builds have no Shizuku dependency. The core build still needs no Android SDK.

The OS can terminate the application on replacement. App data remains and the next launch uses the new build identity. Overdub can roll back a patch, but repairing a bad APK requires another APK with a higher version code. Keep a direct installation link for builds too broken to start.
