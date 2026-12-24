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

## Pull requests

- One topic each, with a line in `CHANGELOG.md` if users notice it.
- New tests have to fail without your change. Say in the pull request that you saw it.
- Entries in `config/detekt/baseline-*.xml` may only be removed, or get another file name when their code moves.
