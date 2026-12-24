# Principles

Short rules for how Overdub is built. Prefer a check that a machine runs over a longer rule here.

| Principle | Rule of thumb |
| --- | --- |
| **Refuse in the build, never on the device** | If an update cannot be exactly right, its build fails with file and line. A crash or a wrong value on a phone is the worst outcome there is ([ADR 0001](../decisions/0001-interpret-updates-on-the-apps-heap.md)). |
| **Native is the reference** | What the interpreter should do is never up for discussion: the same as Kotlin. Add a program that runs both ways ([ADR 0004](../decisions/0004-kotlins-own-tests.md)). |
| **A test has to fail once** | Before you trust a new test, break the code it protects and see it fail. Several of our tests passed at first without checking anything. |
| **Unused means free** | An app without an update must not notice Overdub: no allocation and no lock in the check of a function. |
| **No state between compilations** | The Kotlin daemon compiles several targets at the same time in one process. Everything belongs to one compilation. |
| **One mechanism** | Hot reload, tests and real updates use the same path, so each of them tests the others ([ADR 0008](../decisions/0008-hot-reload-sends-updates.md)). |
| **Old formats may break, silently wrong may not** | Before 1.0 the format of updates and manifests can change at any time, but a mismatch is always detected. |
