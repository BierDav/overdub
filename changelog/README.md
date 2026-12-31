# What is new since the last version

Every pull request that users notice adds a file of its own here, so that no two of them change the same lines. Name it after the topic, such as `windows-compare.md`. It is a list, in the style of [CHANGELOG.md](../CHANGELOG.md):

```md
- **Bold for what most people should read.** Then what was wrong and what happens now, with a [link](../docs/testing.md) from this folder.
  *Migration:* what somebody has to change, indented by two spaces.
```

`python3 scripts/changelog.py` prints everything that is new. A [release](../CONTRIBUTING.md#release-a-version) moves it into `CHANGELOG.md` and removes the files.
