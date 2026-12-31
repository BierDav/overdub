# Try a branch in the installed app

A **track** is the build of a branch next to Main. Each pull request can have one, with a link that works as soon as it is posted. It needs a [deployment server](../server/README.md#tracks-for-branches) that signs these builds. [ADR 0019](decisions/0019-tracks-for-branches.md) has the reasons.

## Set up the app

You need a server that [signs tracks](../server/README.md#tracks-for-branches), and the `publicKey` that `overdub track setup` has printed. Then in the Android application module:

```kotlin
plugins { id("at.quickme.overdub.apk") version "…" }

overdubApk {
    buildTypes = setOf("release")
    server = "https://overdub.example.com/shop"
    publicKey = "…"  // of `overdub keygen`, for Main
    trackKey = "…"   // of `overdub track setup`, for branches
    migrations.from(fileTree("src/main/sqldelight") { include("**/*.sqm") })
    dataVersions.put("photo-library", 12L) // if a library has a database of its own
}
```

- **One `versionCode` for ever.** All release builds of the app share it, so that Android allows every switch. Choose a high one such as `2000000000`: whoever has it can never install a lower one without losing their data.
- **`migrations`** are the files that change the database. With their hashes, the app never opens a build that cannot read its data. A build that brings a new one says so before it is installed. Only list files that never change again: if somebody edits one, even the next Main does not start any more, because it lacks the old one.
- **`dataVersions`** are for data without such files: a name, and a number that only goes up, such as the version of a library that changes its own database. A build opens data of the same or a lower version.
- **Not for Google Play.** It does not allow apps that install themselves from elsewhere, so the plugin refuses to build a bundle of such a build type. Shizuku is refused as well: every branch would get its rights.
- Android 8 (API 26) or newer.

Put the dialogs outside of what a preview can replace, and the bar and the list where they fit:

```kotlin
val updates = rememberApkUpdates(safeToInstall = !isInCall)
val tracks = rememberTracks() // null in builds without a trackKey
Column {
    if (tracks != null) OverdubTrackBar(tracks, onClick = { showTracks = true })
    App()
}
OverdubUpdateDialog(updates)
if (tracks != null) OverdubTrackDialog(tracks)
// in the settings: OverdubTrackList(tracks)
```

For your own UI, collect `tracks.state` and call `open(name)`, `preview(link)`, `confirm(step)` and `cancel()`.

If the app also takes [updates](../README.md#bring-it-to-the-app), ask the track where they come from:

```kotlin
val from = Tracks.get(context)?.updates(OverdubApp)
if (from != null) OverdubApp.start(from.directory, from.publicKeys, from.server)
```

Publish Main with `overdub publish-apk app-release.apk --key overdub.key --server … --release shared/overdub/1.4.0`, signed by yourself and with the same `versionCode`.

## What people see

1. They tap a link. Android opens the app, or a page with **Open in app** and **Install Main**.
2. The app says what it is: pull request, commit, computer, size, and whether there is a way back. Nothing happens before they agree.
3. The app installs the build and closes. After they open it again, a bar shows the track.
4. From the list, they go to another track or back to Main, with their data.

When the pull request is closed, the bar says so. The app never leaves a track by itself. If a build crashes as soon as it starts, **Install Main** on the page of any link repairs that. If the build had changed the database, Main cannot read the data: it does not start, says so and opens the settings of Android, where people can delete the data. Or they wait for a build of Main that has the change.

A build of a branch can do everything that the app can. Only people whose code you would run should have a token for tracks.

## Share a checkout

```sh
overdub share
# https://overdub.example.com/shop/track/new-camera
```

One command builds the app on your computer, uploads it and prints the link. The server, the build type and the APK come from `overdubApk`. Run it again after more changes: the link stays the same.

- **It builds without R8 and as one APK**, because somebody waits for the link. Such a build is larger and a little slower than Main. The file is not signed, whatever the build file says. It skips lint as well. For your own settings, look for the Gradle property `overdub.share`: it is `build` here and `live` in a [live preview](#live-previews-by-link).
- **Several variants:** say which one people have installed with `shareVariant = "freeRelease"` in `overdubApk`. If several apps have tracks, pass `--module :androidApp`.
- **The title** is that of the pull request, or else of the last commit that only this branch has, or `--title`. If the [GitHub CLI](https://cli.github.com) finds an open pull request of the branch in `origin`, the track also gets its number.
- **The token** comes from `OVERDUB_TOKEN`, or from the file `~/.config/overdub/tokens/<host>/<app>`. `overdub track token` makes one for [each computer](../server/README.md#tracks-for-branches).
- **The branch** is the one that is checked out, or `--branch`. What cannot be in the name of a track becomes `-`, followed by a short hash. Publishing again replaces the build under the same link.
- **Only what is new is sent.** Two builds of an app have most of their files in common. The server says which ones it has from the last build of the branch, or else of the app, and puts the APK together again. For a messenger of 108 MB that was 4 MB. A build with R8 has more that is new, because it changes the code as a whole.
- **An update instead of an APK** is a matter of KB. If a change fits into one, run `overdub update`, then `overdub track publish --server …`. It reaches devices whose installed build it was made for.
- People see the commit, the name of the token, and whether the computer had changes that are not pushed.

If you have built the APK yourself, `overdub track publish --apk app-release-unsigned.apk --server …` uploads it.

The server refuses an APK that could not find its way back to Main: another application ID or `versionCode`, a debuggable build, other Overdub settings, or one with Shizuku.

## Live previews by link

A change that [hot reload](../README.md#hot-reload) can show needs no build and no upload:

```sh
overdub share --live
# overdub://dev/8f3c…
# https://overdub.example.com/shop/dev#8f3c….BKd….MEU….dDMv…
# this computer is 1a2b-3c4d-5e6f
```

The second line opens this checkout in the installed app, as long as the command runs. The part after `#` never reaches the server. The command says so if a change needs a build instead.

**It has to know the build on the phone.** That can be the last build of this checkout, or one of the last ten releases of Main if you publish them with their files. `overdub release` writes these:

```sh
overdub publish-apk app-release.apk --key overdub.key --server … --release shared/overdub/1.4.0
```

Run it in the root of the checkout, or in a folder with the files at the same path. The command puts them there in other checkouts, where Git and a plain `overdub update` ignore them. They name all functions of the app, so the server gives them only to computers with a token.

The build needs `overdub-dev` and `embedInventory = true`, and passes the checkout on:

```kotlin
val state by tracks.state.collectAsState()
OverdubDev(OverdubApp, server = state.devServer) { App() }
```

The app refuses a computer that it does not know until somebody trusts it. After that, all checkouts of this computer need only the normal confirmation. **Delete everything** forgets the computers as well. Its key is in `~/.config/overdub/computer.key`. A preview ends with the app, or with `stopPreview()`. The list keeps the last five by the name of their branch, so people can show them again without the link.

**Use `https` links in chats.** Many of them drop `overdub://`. The page has a button for browsers that do not open the app by themselves.

## Show it as a pull request, and end it

The server learns the number of a pull request from a small job, which also ends the track. The job has no secret and does not run code of the pull request:

```yaml
name: Track
on:
  pull_request_target:
    types: [opened, reopened, synchronize, edited, closed]
permissions:
  id-token: write
jobs:
  track:
    runs-on: ubuntu-latest
    if: github.event.pull_request.head.repo.full_name == github.repository
    steps:
      - env:
          SERVER: https://overdub.example.com
          APP: shop
          BRANCH: ${{ github.event.pull_request.head.ref }}
          NUMBER: ${{ github.event.pull_request.number }}
          TITLE: ${{ github.event.pull_request.title }}
          ACTION: ${{ github.event.action == 'closed' && 'end' || 'pull' }}
        run: |
          token=$(curl -sSf -H "Authorization: Bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \
            "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=$SERVER" | jq -r .value)
          status=$(curl -sS -o answer.txt -w '%{http_code}' -G -X POST -H "Authorization: Bearer $token" \
            "$SERVER/$APP/tracks/$ACTION" \
            --data-urlencode "branch=$BRANCH" --data-urlencode "number=$NUMBER" --data-urlencode "title=$TITLE")
          cat answer.txt
          [[ $status == 2?? || $status == 404 ]] # not every pull request has a track
```

`overdub track name 42` and `overdub track end` do the same by hand. A pull request without a track is no problem for the job.
