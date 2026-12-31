#!/usr/bin/env python3
"""Compares the documentation with the repository. Needs only Python.

- docs/architecture/primitives.yaml: every primitive is complete and its paths exist.
- Every module in settings.gradle.kts belongs to a primitive, and so does every ADR.
- docs/decisions/index.md lists every ADR with the title and date in the file.
- Every relative link in a Markdown file leads somewhere.
- Every file in `changelog` fits into the list of a version.
"""

import re
import subprocess
import sys
from pathlib import Path

import changelog

ROOT = Path(__file__).resolve().parent.parent
MAP = ROOT / "docs/architecture/primitives.yaml"
DECISIONS = ROOT / "docs/decisions"
errors: list[str] = []


def read_map() -> tuple[set[str], list[dict]]:
    """The part of YAML that the map uses: lists of maps with texts and lists of texts."""
    groups: set[str] = set()
    primitives: list[dict] = []
    section, items = "", None
    for number, raw in enumerate(MAP.read_text(encoding="utf-8").splitlines(), 1):
        line = raw.split(" #", 1)[0].rstrip()
        if not line or line.startswith("#"):
            continue
        if m := re.fullmatch(r"(\w+):.*", line):
            section = m[1]
        elif m := re.fullmatch(r"  - id: (\S+)", line):
            if section == "groups":
                groups.add(m[1])
            else:
                primitives.append({"id": m[1]})
        elif m := re.fullmatch(r"    (\w+):(?: (.+))?", line):
            if section == "primitives":
                items = primitives[-1][m[1]] = m[2] or []
        elif (m := re.fullmatch(r"      - (.+)", line)) and isinstance(items, list):
            items.append(m[1])
        else:
            errors.append(f"primitives.yaml:{number}: cannot read this line")
    return groups, primitives


def check_map() -> None:
    groups, primitives = read_map()
    ids = [p["id"] for p in primitives]
    errors.extend(f"primitive {i} is there twice" for i in {i for i in ids if ids.count(i) > 1})
    for p in primitives:
        errors.extend(f"primitive {p['id']} has no {k}" for k in ("name", "summary", "code") if not p.get(k))
        if p.get("group") not in groups:
            errors.append(f"primitive {p['id']} has no group from the list")
        for path in [*p.get("code", []), *p.get("docs", []), *p.get("adrs", [])]:
            if not (ROOT / path).exists():
                errors.append(f"primitive {p['id']}: {path} does not exist")
    code = [path for p in primitives for path in p.get("code", [])]
    modules = re.findall(r'":([\w-]+)"', (ROOT / "settings.gradle.kts").read_text(encoding="utf-8"))
    for module in modules:
        folder = f"modules/{module.removeprefix('overdub-')}/"  # see ADR 0002
        if not any(path.startswith(folder) for path in code):
            errors.append(f"module {module} belongs to no primitive")
    adrs = {path for p in primitives for path in p.get("adrs", [])}
    for file in DECISIONS.glob("[0-9]*.md"):
        if file.relative_to(ROOT).as_posix() not in adrs:
            errors.append(f"{file.name} belongs to no primitive")


def check_decisions() -> None:
    index = (DECISIONS / "index.md").read_text(encoding="utf-8")
    rows = {
        m[2]: m.groups()
        for m in re.finditer(r"^\| \[(\d{4})\]\((\S+?)\) \| (.+?) \| (.+?) \| (\S+) \|$", index, re.M)
    }
    files = {f.name: f.read_text(encoding="utf-8") for f in DECISIONS.glob("[0-9]*.md")}
    errors.extend(f"{name} is not in the index of decisions" for name in files.keys() - rows.keys())
    errors.extend(f"the index of decisions names {name}, which is missing" for name in rows.keys() - files.keys())
    for name in files.keys() & rows.keys():
        number, _, title, status, date = rows[name]
        text = files[name]
        if not text.startswith(f"# ADR {number}: {title}\n"):
            errors.append(f"{name}: the title differs from the index")
        if f"- **Date:** {date}\n" not in text:
            errors.append(f"{name}: the date differs from the index")
        if f"- **Status:** {status.split(' ')[0]}" not in text:
            errors.append(f"{name}: the status differs from the index")
        for heading in ("Context", "Decision", "Consequences"):
            if f"\n## {heading}\n" not in text:
                errors.append(f"{name} has no section {heading}")


def check_links() -> None:
    listed = subprocess.run(
        ["git", "ls-files", "-co", "--exclude-standard", "*.md"],
        cwd=ROOT, capture_output=True, text=True, check=True,
    ).stdout.split("\n")
    for name in filter(None, listed):
        file = ROOT / name
        if not file.exists():
            continue
        text = re.sub(r"```.*?```", "", file.read_text(encoding="utf-8"), flags=re.S)
        links = re.findall(r"\]\(([^)\s]+)\)", text) + re.findall(r'(?:src|srcset|href)="([^"]+)"', text)
        for link in links:
            path = link.split("#")[0]
            if path and "://" not in path and not path.startswith("mailto:"):
                if not (file.parent / path).exists():
                    errors.append(f"{name}: {link} leads nowhere")


check_map()
check_decisions()
check_links()
errors.extend(changelog.problems())
for error in sorted(errors):
    print(error, file=sys.stderr)
print(f"{len(errors)} problems" if errors else "documentation and repository agree")
sys.exit(bool(errors))
