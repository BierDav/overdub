#!/usr/bin/env python3
"""Joins changelog files in a temporary folder."""

from pathlib import Path
import tempfile
import unittest

import changelog

OLD = "## 0.1.0 (2026-01-01)\n\n- First.\n"


class ChangelogTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        (self.root / "changelog").mkdir()
        (self.root / "changelog/README.md").write_text("# How\n")
        self.write("- Before. [a](docs/a.md)\n\n")

    def write(self, news: str, **files: str):
        (self.root / "CHANGELOG.md").write_text(f"# Changelog\n\nHello.\n\n## Unreleased\n\n{news}{OLD}")
        for name, text in files.items():
            (self.root / f"changelog/{name}.md").write_text(text)

    def text(self) -> str:
        return (self.root / "CHANGELOG.md").read_text()

    def test_a_release_takes_everything_and_removes_the_files(self):
        self.write("- Before. [a](docs/a.md)\n\n", b="- B.\n  *Migration:* [b](../docs/b.md#x)\n", a="- A.\n\n")
        self.assertEqual([], changelog.problems(self.root))
        changelog.release("0.2.0-beta.1", "2026-02-02", self.root)
        self.assertEqual(
            "# Changelog\n\nHello.\n\n## Unreleased\n\n## 0.2.0-beta.1 (2026-02-02)\n\n"
            "- Before. [a](docs/a.md)\n- A.\n- B.\n  *Migration:* [b](docs/b.md#x)\n\n" + OLD,
            self.text(),
        )
        self.assertEqual(["README.md"], [f.name for f in (self.root / "changelog").iterdir()])

    def test_two_releases_in_a_row(self):
        changelog.release("0.2.0", "2026-02-02", self.root)
        self.write_file("later", "- Later.\n")
        changelog.release("0.3.0", "2026-03-03", self.root)
        self.assertIn("## Unreleased\n\n## 0.3.0 (2026-03-03)\n\n- Later.\n\n## 0.2.0 (2026-02-02)\n\n- Before.", self.text())

    def write_file(self, name: str, text: str):
        (self.root / f"changelog/{name}.md").write_text(text)

    def test_a_refused_release_changes_nothing(self):
        self.write_file("a", "- A.\n")
        before = self.text()
        for version in ("0.1.0", "v0.2.0", "next"):
            with self.subTest(version=version), self.assertRaises(ValueError):
                changelog.release(version, "2026-02-02", self.root)
        self.assertEqual(before, self.text())
        self.assertTrue((self.root / "changelog/a.md").exists())

    def test_nothing_new(self):
        self.write("")
        with self.assertRaises(ValueError):
            changelog.release("0.2.0", "2026-02-02", self.root)

    def test_what_does_not_fit_into_the_list(self):
        for text in ("", "Text.\n", "- A.\nText.\n", "## Title\n"):
            with self.subTest(text=text):
                self.write_file("a", text)
                self.assertEqual(1, len(changelog.problems(self.root)))
        (self.root / "changelog/a.md").unlink()
        (self.root / "changelog/a.txt").write_text("- A.\n")
        self.assertEqual(1, len(changelog.problems(self.root)))


if __name__ == "__main__":
    unittest.main()
