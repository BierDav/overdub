# Contributing

## Setup

You need JDK 17 or newer. A Mac with Xcode is only needed for the parts for iOS and macOS; everywhere else Gradle leaves them out.

```sh
./gradlew spotlessApply detekt        # format and check
./gradlew :overdub-compiler:test      # the tests you need most often
python3 scripts/check-docs.py         # do the documents match the code?
```

[docs/testing.md](docs/testing.md) says which tests a change needs. CI runs all of them, and on `main` the ones with the plugin of the last version, which take longer. `gh workflow run released-plugin.yml --ref <branch>` starts these for a branch.

## Find your way

- [docs/architecture/primitives.yaml](docs/architecture/primitives.yaml): the parts and where their code is
- [docs/decisions/index.md](docs/decisions/index.md): why things are the way they are
- [docs/principles/index.md](docs/principles/index.md): rules for new code

## Decisions

Write an ADR if a change is expensive to take back or if someone will ask "why is it like this?". Copy the headings of an existing one: *Context*, *Decision*, *Consequences*. Add it to the index and to the map of parts. If a decision changes, change its ADR and say in a line *Changed* when and what. If another decision replaces it, write a new ADR.

An idea that is not decided yet belongs into [docs/proposals](docs/proposals).

## A new Kotlin version

1. Follow [Kotlin versions](docs/kotlin-versions.md). Update the version catalog, the compiler selection table and any adapter needed by that compiler. Keep the shared libraries on the oldest supported compiler.
2. Run `conformanceTest`. It downloads the tests of the new version.
3. Go through the new failures: a bug of ours, a new language feature, or a program that never worked in this setup.
4. Update the version in `README.md`, `samples/` and the tests of the Gradle plugin.

## Release a version

1. Run `python3 scripts/changelog.py 0.1.0`. It moves everything new, also from the files in [`changelog`](changelog/README.md), under a heading with the version and the date. Read the result, put what matters most first and add a sentence about the version as a whole if it needs one. Then change the version wherever the last one is named as the current one: `git grep -nF beta.10 -- . ':!CHANGELOG.md'` finds it in `README.md` and `docs`. Remove the hint in "Use it in an app" about what is newer than the last version. Before a version that people should ship in a store, decide about the warning at the top of the README, too. Merge that.
2. Wait until CI and [Released plugin](.github/workflows/released-plugin.yml) have passed on that commit of `main`. The second one runs every test of the compiler plugin, except for those of hot reload, with store builds of the last version, so it says whether updates for apps in the store still work. Then push a tag on that commit: `git tag v0.1.0 && git push origin v0.1.0`. A version for trying out looks like `v0.2.0-beta.1`.

[`release.yml`](.github/workflows/release.yml) runs the plugin jobs of CI with the tagged version and at the same time builds the CLI and Maven repository on a Mac. It publishes only if both succeed. It publishes the same two ZIPs to GitHub Releases and GHCR. A tag like `v0.2.0-beta.1` skips Maven Central entirely. Only a stable tag like `v0.2.0` runs the Central job.

GHCR uses the version without the leading `v`. The two ZIPs are named layers in `ghcr.io/<owner>/overdub:<version>`. The job also tags the tested, multi-architecture `overdub-server:sha-<commit>` as `overdub-server:<version>` if it exists. If the server workflow is still running, rerun the GHCR job after it finishes. Publishing uses the workflow's package write permission. On first publication, check package visibility and the repository's Actions access in GitHub package settings.

Rerun failed jobs without moving a published version. The registry publisher checks the digest and refuses to replace different content at the same tag. Once a version has been published, changes need a new version. If a stable upload fails, the workflow stops before announcing the release.

To build the release archives locally, run `./gradlew releaseFiles -Poverdub.android=true -Poverdub.version=0.1.0` with the Android SDK on a Mac. Other computers leave out the Apple targets. The files are in `build/release`.

### Signing and Maven Central

Set the two signing secrets for signed Maven bundles, including prereleases. Stable releases need all four secrets to publish to Maven Central. Without them the workflow warns and continues with GitHub Releases and GHCR.

| Secret | Where it comes from |
| --- | --- |
| `MAVEN_CENTRAL_USERNAME`, `MAVEN_CENTRAL_PASSWORD` | *Generate User Token* on [central.sonatype.com/usertoken](https://central.sonatype.com/usertoken). They are not the login. The account needs the namespace `at.quickme`. |
| `SIGNING_KEY`, `SIGNING_PASSWORD` | A GPG key only for this, see below, and its password. |

Make the key once. The name and address you enter are public:

```sh
gpg --quick-generate-key "Overdub <address>" rsa4096 sign never    # asks for a password
gpg --list-keys                                                    # shows the long ID
gpg --keyserver keyserver.ubuntu.com --send-keys <ID>              # Central looks for it there
gpg --armor --export-secret-keys <ID> | gh secret set SIGNING_KEY
gh secret set SIGNING_PASSWORD                                     # and the two others like this
```

Keep a copy of the key and the password in a safe place.

## Pull requests

- One topic each. If users notice it, add a file to [`changelog`](changelog/README.md) and leave `CHANGELOG.md` alone, so that a merge does not send the other pull requests back into CI.
- Open it as a draft. Mark it as ready when it is reviewed and next to be merged: that starts the [Mac jobs](docs/testing.md#running-a-ci-job-locally).
- New tests have to fail without your change. Say in the pull request that you saw it.
- Entries in `config/detekt/baseline-*.xml` may only be removed, or get another file name when their code moves.
