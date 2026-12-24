# Contributing

## Setup

You need JDK 17 or newer. A Mac with Xcode is only needed for the parts for iOS and macOS; everywhere else Gradle leaves them out.

```sh
./gradlew spotlessApply detekt        # format and check
./gradlew :overdub-compiler:test      # the tests you need most often
python3 scripts/check-docs.py         # do the documents match the code?
```

[docs/testing.md](docs/testing.md) says which tests a change needs. CI runs all of them.

## Find your way

- [docs/architecture/primitives.yaml](docs/architecture/primitives.yaml): the parts and where their code is
- [docs/decisions/index.md](docs/decisions/index.md): why things are the way they are
- [docs/principles/index.md](docs/principles/index.md): rules for new code

## Decisions

Write an ADR if a change is expensive to take back or if someone will ask "why is it like this?". Copy the headings of an existing one: *Context*, *Decision*, *Consequences*. Add it to the index and to the map of parts. If a decision changes, change its ADR and say in a line *Changed* when and what. If another decision replaces it, write a new ADR.

An idea that is not decided yet belongs into [docs/proposals](docs/proposals).

## A new Kotlin version

1. Change `kotlin` in `gradle/libs.versions.toml` and make it compile. The internals of the compiler change with every version.
2. Run `conformanceTest`. It downloads the tests of the new version.
3. Go through the new failures: a bug of ours, a new language feature, or a program that never worked in this setup.
4. Update the version in `README.md`, `samples/` and the tests of the Gradle plugin.

## Release a version

1. In `CHANGELOG.md`, rename *Unreleased* to the version with the date, and put a new, empty *Unreleased* above it. Change the version in "Use it in an app" in `README.md`. Merge that.
2. Wait until CI has passed on `main`. Then push a tag on that commit: `git tag v0.1.0 && git push origin v0.1.0`. A version for trying out looks like `v0.2.0-beta.1`.

[`release.yml`](.github/workflows/release.yml) does the rest: it uses this version in small apps, publishes it on Maven Central, and makes a GitHub release with `overdub-cli-<version>.zip` and `overdub-maven-<version>.zip`. If a step fails, nothing after it happens. Then run the failed jobs again, or all jobs after a change to the signing key. If the code has to change, delete the tag and push it on the new commit. That only works as long as the version is not on Maven Central: there it stays forever, and changed code needs a new version.

To see the files without a release, run `./gradlew releaseFiles -Poverdub.version=0.1.0` on a Mac. They are in `build/release`, without signatures. Other computers leave out the parts for iOS and macOS.

### Secrets for Maven Central

Without these four secrets of the repository, the workflow skips Maven Central, says so, and only makes the GitHub release.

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

- One topic each, with a line in `CHANGELOG.md` if users notice it.
- New tests have to fail without your change. Say in the pull request that you saw it.
- Entries in `config/detekt/baseline-*.xml` may only be removed, or get another file name when their code moves.
