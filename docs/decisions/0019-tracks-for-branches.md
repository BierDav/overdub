# ADR 0019: Branches are tracks in the release app

- **Status:** accepted
- **Date:** 2026-12-28
- **Changed:** 2026-12-29: tokens open the keys, not a secret of the server.

## Context

A pull request should be tried on a phone before it is merged, in the app that is already there, with its account and data. Until now there was one active rollout per app, so a build of a branch would have replaced Main. Only debuggable APKs could be published, which needs a second app. And Android refuses an APK with a lower `versionCode`, so there was no way back.

## Decision

**A track is an APK channel with the name of a branch**, next to `main`. Each track has its own active APK and its own updates below `/<app>/track/<track>`. An APK and an update do not end each other any more, also on Main. A track has no steps and never pauses: who chooses it gets what is on it.

**All release builds of an app share one `versionCode`.** Android refuses only a lower one. Which build is newer is decided by the signed time of publication. We tried it on Android 17: a build with an equal code installs in both directions and keeps the data, one with a lower code does not. An APK says that it is one of these with `switchable`, and a client from before refuses it.

**The server signs the tracks.** The computer of an agent builds an unsigned release APK and uploads it with a token that can only publish tracks. The server checks the application ID, the `versionCode`, that it is not debuggable, and that its Overdub settings are those of the app. Then it signs it with the key that Android knows the app by, and signs the descriptor with a key only for tracks. It makes that key itself.

**Only a token opens these keys.** They are encrypted with a random key for each app, and the database has that one only encrypted with each token that may sign. So nobody can sign with a copy of the database, and the server only while somebody uploads. The token of the setup makes those of the computers, because the server alone cannot. At first one secret in the settings of the server encrypted the keys of all apps. That put all users into the hands of one secret, and only the admin could set up an app.

**The key of Main stays away from the server.** The app takes it only for Main, and the key for tracks only for tracks. So [ADR 0010](0010-optional-deployment-server.md) still holds for everybody who has not chosen a track.

**GitHub Actions cannot publish a track.** The identity of a job says only which repository it is from, and in a pull request anybody could have written the job. It can give a track its number and end it.

**A link names a track or a checkout, and nothing else.** Server, keys and certificate come from the installed app, and nothing happens before the user agrees. The link to a checkout is signed by its computer. The app asks once whether to trust the computer, and refuses everything from others.

**No build opens data that it cannot read.** Each one lists the hashes of its database migrations, or a version where there are no such files, and the phone remembers all that have ever run. If the target lacks one, the app offers to wait or to begin without data. A build that somebody installs by hand does not start in that case. We do not restore an old copy: that can break the encryption of a messenger.

**The app says what a track is made of.** `overdub share` asks Gradle for the server, the variant and the APK, so no app needs a script of its own. The server keeps the files of the last releases of Main, because a live preview compares with the build on the phone, and that is seldom one of this computer. They name all functions of the app, so they need a token.

**The app never leaves a track by itself**, also not when it has ended.

**Files go early, the history stays.** A replaced APK goes after an hour, that of an ended track after a day, and a track that nobody touched for 14 days ends. Main keeps the last two of each channel, and the last one that everybody got.

## Alternatives

- **Rising `versionCode`, with Main built again for each way back:** a second APK for every push, and no way to an older branch.
- **A separate app for each branch:** it has no session.
- **Groups:** they choose who gets the build, but there is still only one.
- **Building in CI:** the link has to work as soon as it is posted, and a build there takes 15 to 20 minutes.
- **The APK key on the computers that build:** every agent there could copy it.
- **A separate service for signing:** one more thing to run. Whoever takes over the server could ask it to sign as well.

## Consequences

- Whoever takes over a server that signs can build an APK that Android takes for the app, and bring code to people who choose a track. They cannot bring any to Main through Overdub. For that they have to wait until somebody uses a token.
- If all tokens that open the keys are lost, the app needs a new `trackKey`, and with it a new build of Main.
- A build of a branch can read everything that the app can. A token for tracks is worth as much as that. It can be revoked, but a signed APK that somebody has kept installs for ever.
- Once an app has the common `versionCode`, it cannot leave it: a lower one would need a new installation. Android no longer prevents an older signed build either, only Overdub does.
- The names of tracks, their titles and their commits are public for whoever knows the address of the app, like its files.
- The database gets new columns and another index. An older server does not start with it, so going back needs a backup.
