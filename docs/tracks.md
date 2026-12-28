# Try a branch in the installed app

A **track** is the build of a branch next to Main. Each pull request can have one, with a link that works as soon as it is posted. It needs a [deployment server](../server/README.md#tracks-for-branches) that signs these builds. [ADR 0019](decisions/0019-tracks-for-branches.md) has the reasons.

## Publish

Build on your own computer, upload, and post the link. `--server` is the address of the app on the server.

```sh
overdub track publish --server https://overdub.example.com/shop --apk app-release-unsigned.apk --title "New camera"
# https://overdub.example.com/shop/track/new-camera
```

- **The token** comes from `OVERDUB_TOKEN`, or from the file `~/.config/overdub/tokens/<host>/<app>`. Use a *token for tracks* from the settings of the app.
- **The branch** is the one that is checked out, or `--branch`. What cannot be in the name of a track becomes `-`, followed by a short hash. Publishing again replaces the build under the same link.
- **An update instead of an APK** is a matter of KB. If a change fits into one, run `overdub update` and leave out `--apk`. It reaches devices whose installed build it was made for.
- People see the commit, the name of the token, and whether the computer had changes that are not pushed.

The server refuses an APK that could not find its way back to Main: another application ID or `versionCode`, a debuggable build, other Overdub settings, or one with Shizuku.

## Show it as a pull request, and end it

The server learns the number of a pull request from a small job, which also ends the track. The job has no secret and does not run code of the pull request:

```yaml
name: Track
on:
  pull_request_target:
    types: [opened, reopened, edited, closed]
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
          curl -sS -G -X POST -H "Authorization: Bearer $token" "$SERVER/$APP/tracks/$ACTION" \
            --data-urlencode "branch=$BRANCH" --data-urlencode "number=$NUMBER" --data-urlencode "title=$TITLE"
```

`overdub track name 42` and `overdub track end` do the same by hand. A pull request without a track is no problem for the job.
