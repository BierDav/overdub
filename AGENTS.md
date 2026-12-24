# AGENTS.md

Entry point for agents that work on **Overdub**. Keep it short, details belong into the linked files.

## Maps

- **Principles:** [docs/principles/index.md](docs/principles/index.md)
- **Parts and their code:** [docs/architecture/primitives.yaml](docs/architecture/primitives.yaml)
- **Decisions (ADRs):** [docs/decisions/index.md](docs/decisions/index.md)
- **Tests, and which one to run:** [docs/testing.md](docs/testing.md)
- **Setup, commands and pull requests:** [CONTRIBUTING.md](CONTRIBUTING.md)

## Agreements

- A change to the package `codegen`, `Thunks.kt`, `Interp.kt` or the opcodes needs the whole conformance suite, not only the unit tests.
- A new test counts once you have seen it fail without your change.
- Never add an entry to a detekt baseline. If code moves to another file, its entry moves along. Add an entry to `known-failures.txt` only with a reason.
- Update docs, the map of parts and `CHANGELOG.md` in the same change. `python3 scripts/check-docs.py` finds what is missing.
- If the same review comment comes twice, turn it into a check.
