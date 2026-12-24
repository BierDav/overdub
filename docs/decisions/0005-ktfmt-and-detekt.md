# ADR 0005: ktfmt formats, detekt checks, and the baseline only shrinks

- **Status:** accepted
- **Date:** 2026-12-23
- **Changed:** 2026-12-24. An entry of the baseline moves along with its code.

## Context

Rules that nobody checks are not followed, and a discussion about formatting costs more than any format is worth. At the same time the compiler plugin has functions with several hundred lines from its time as a prototype. Rewriting them all at once would be the riskiest change this project can make.

## Decision

- **ktfmt** in the Kotlin style, run by Spotless, formats everything. It has no options, so there is nothing to discuss.
- **detekt** checks everything else, with its default rules. Every exception is in [`config/detekt/detekt.yml`](../../config/detekt/detekt.yml) with a reason.
- Older findings are in a **baseline** per module (`config/detekt/baseline-<module>.xml`). New code gets no entry there: entries may only be removed. detekt puts the name of the file into an entry, so it changes when its function moves to another file. That is allowed as long as the code stays the same and the number of entries does not grow.
- CI runs both. `./gradlew spotlessApply detekt` does the same on your computer.

## Consequences

- Whoever splits one of the big functions removes its entry, and it stays split.
- Large files can be split without rewriting their functions first. Before, the rule kept `FnGen.kt` at 2,400 lines.
- What is still in the baseline is visible debt: mostly the length of `hostBuild`, `patch` and the code generator.
- After an update of ktfmt, one commit changes many files.
