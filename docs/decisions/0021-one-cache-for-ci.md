# ADR 0021: CI shares one small cache and answers in five minutes

- **Status:** accepted
- **Date:** 2026-12-31
- **Changed:** 2026-12-31. Drafts leave out the Mac jobs. With eleven open pull requests, a Mac job waited 22 minutes for its turn and ran for six.

## Context

A pull request waited 8 to 20 minutes for CI, and a release almost an hour. Every job saved a Gradle cache of its own. Together they had 13 GB, and GitHub keeps 10 GB for a repository. So the caches threw each other out, and most jobs loaded every library and compiled every module anew before their first test. The release ran all tests of the Gradle plugin one after the other on a single Mac.

GitHub runs 20 of our jobs at the same time, and 5 of these on Macs. More jobs than that only wait for each other.

## Decision

CI has five minutes, from the push to `Verify`. A change that makes it slower has to make something else faster.

- One workflow, `cache.yml`, writes the caches after a push to `main`. All other jobs only read them, through the action in `.github/actions/gradle`. There is one cache for each kind of job: Linux, Android, the server, Mac and Windows.
- The libraries are saved only if a build file changes. The results of the compilers are saved for every commit on `main`, without the ones of older commits.
- Of Kotlin/Native only the compiled libraries are saved. Restoring the compiler took longer than loading it again.
- Groups of tests take about the same time. Tests that wait for a Gradle daemon run in pairs.
- A release runs the jobs of CI that use its version, next to the build and not before it.

## Consequences

- A pull request compiles what it changes and what depends on that. A change to the runtime still compiles almost everything in every job.
- The first runs after a new version of a library are slower, until `cache.yml` has finished on `main`.
- A task that is not cacheable costs its time in every job. Declare its inputs and make it cacheable.
- A new job needs a place among the 20. Look for one that it fits into first.
- No test was dropped. What gets into `main` has passed every one of them, in the run of its pull request or of the last one in its [train](../testing.md#running-a-ci-job-locally). The Mac ones only run once a pull request is no draft any more, so a mistake that only a Mac finds shows up later.
