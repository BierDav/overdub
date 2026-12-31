# Overdub

Overdub ships updates for Compose Multiplatform apps. When changing how
patches are produced or interpreted, check both sides of the format.

- Find the owner in the [component map](docs/architecture/primitives.yaml).
  Consult the relevant [principles](docs/principles/index.md) and
  [decisions](docs/decisions/index.md) before changing contracts.
- Choose checks from [testing](docs/testing.md). Follow
  [contributing](CONTRIBUTING.md) for setup, PRs and releases.

## Agreements

- A change to the package `codegen`, `Thunks.kt`, `Interp.kt` or the opcodes needs the whole conformance suite, not only the unit tests.
- A new test counts once you have seen it fail without your change.
- Never add an entry to a detekt baseline. If code moves to another file, its entry moves along. Add an entry to `known-failures.txt` only with a reason.
- Update docs and the map of parts in the same change. Describe what users notice in [a new file in `changelog`](changelog/README.md), never in `CHANGELOG.md`. `python3 scripts/check-docs.py` finds what is missing.
- If the same review comment comes twice, turn it into a check.
