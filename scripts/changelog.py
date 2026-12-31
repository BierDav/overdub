#!/usr/bin/env python3
"""Joins the files in `changelog` for a release. Needs only Python.

  python3 scripts/changelog.py                 prints what is new since the last version
  python3 scripts/changelog.py 0.2.0-beta.1    moves it into CHANGELOG.md under this version
"""

import datetime
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HEADING = "## Unreleased\n"


def files(root: Path) -> list[Path]:
    return sorted(f for f in (root / "changelog").glob("*") if f.name != "README.md")


def problems(root: Path = ROOT) -> list[str]:
    """What would not fit into the list of a version."""
    found = []
    for file in files(root):
        name = f"changelog/{file.name}"
        if file.suffix != ".md" or not file.is_file():
            found.append(f"{name}: only .md files belong here")
            continue
        lines = file.read_text(encoding="utf-8").splitlines()
        if not lines or not lines[0].startswith("- "):
            found.append(f"{name} has to start with '- '")
        elif bad := next((n for n, x in enumerate(lines, 1) if x.strip() and not x.startswith(("- ", "  "))), None):
            found.append(f"{name}:{bad}: start with '- ', or indent by two spaces what belongs to the entry above")
    if (root / "CHANGELOG.md").read_text(encoding="utf-8").count(f"\n{HEADING}") != 1:
        found.append("CHANGELOG.md needs exactly one heading 'Unreleased'")
    return found


def split(root: Path) -> tuple[str, str, str]:
    """CHANGELOG.md before the news, the news with those of the files, and the older versions."""
    before, rest = (root / "CHANGELOG.md").read_text(encoding="utf-8").split(HEADING)
    old = re.search(r"^## ", rest, re.M)
    end = old.start() if old else len(rest)
    # The links start in the folder of the file, those in CHANGELOG.md one folder higher.
    entries = [f.read_text(encoding="utf-8").strip().replace("](../", "](") for f in files(root)]
    news = "\n".join(filter(None, [rest[:end].strip(), *entries]))
    return before + HEADING, news, rest[end:]


def release(version: str, date: str, root: Path = ROOT) -> None:
    if not re.fullmatch(r"\d+\.\d+\.\d+(-[0-9A-Za-z.]+)?", version):
        raise ValueError(f"{version} is not a version such as 0.2.0 or 0.2.0-beta.1")
    before, news, old = split(root)
    if f"\n## {version} (" in f"\n{old}":
        raise ValueError(f"{version} is already in CHANGELOG.md")
    if not news:
        raise ValueError("nothing is new")
    text = f"{before}\n## {version} ({date})\n\n{news}\n\n{old}"
    (root / "CHANGELOG.md").write_text(text.rstrip("\n") + "\n", encoding="utf-8")
    for file in files(root):
        file.unlink()


if __name__ == "__main__":
    if len(sys.argv) > 2 or sys.argv[1:2] in (["-h"], ["--help"]):
        sys.exit(__doc__)
    if found := problems():
        sys.exit("\n".join(found))
    try:
        if len(sys.argv) == 2:
            release(sys.argv[1], datetime.date.today().isoformat())
        else:
            print(split(ROOT)[1])
    except ValueError as error:
        sys.exit(str(error))
