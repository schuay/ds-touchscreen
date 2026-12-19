#!/usr/bin/env python3
# Copyright 2026 The azahar-touchscreen developers
# SPDX-License-Identifier: MIT

"""Add or check the MIT SPDX header on tracked source files.

The operation is idempotent. JSON, XML, and Markdown rely on the top-level
LICENSE.

    scripts/add-license-headers.py . --check     # CI/pre-commit: report only
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

SLASH_HEADER = "// Copyright 2026 The azahar-touchscreen developers\n// SPDX-License-Identifier: MIT\n"
HASH_HEADER = "# Copyright 2026 The azahar-touchscreen developers\n# SPDX-License-Identifier: MIT\n"

SLASH_SUFFIXES = {".kt", ".kts"}
HASH_SUFFIXES = {".py", ".sh"}

# Match the anchored SPDX line so edited copyright holders don't receive a
# duplicate header. Mentions of SPDX elsewhere in the file don't count.
SLASH_MARKER = re.compile(r"^// SPDX-License-Identifier:")
HASH_MARKER = re.compile(r"^# SPDX-License-Identifier:")

# Allow room for a shebang before the header.
HEAD_LINES = 4

# Generated or vendored wrapper scripts retain their upstream headers.
EXCLUDE_NAMES = {"gradlew", "gradlew.bat"}


def comment_style(path: Path) -> tuple[str, re.Pattern[str]] | None:
    """Return ``(header, marker)`` for ``path``, or ``None`` if unsupported."""
    if path.name in EXCLUDE_NAMES:
        return None
    if "vendor" in path.parts:
        return None
    if path.suffix in SLASH_SUFFIXES:
        return SLASH_HEADER, SLASH_MARKER
    if path.suffix in HASH_SUFFIXES:
        return HASH_HEADER, HASH_MARKER
    if path.parent.name == "scripts" and not path.suffix:
        return HASH_HEADER, HASH_MARKER
    return None


def is_candidate(path: Path) -> bool:
    """Return whether ``path`` should carry a header."""
    return comment_style(path) is not None


def problem(path: Path) -> str | None:
    """Return the header defect in ``path``, if any."""
    style = comment_style(path)
    if style is None:
        return None
    _, marker = style
    lines = path.read_text().split("\n")
    for i, line in enumerate(lines[:HEAD_LINES]):
        if marker.match(line):
            if i + 1 < len(lines) and lines[i + 1].strip():
                return "header not separated"
            return None
    return "missing header"


def targets(root: Path) -> list[Path]:
    out = subprocess.run(
        ["git", "ls-files", "-z"],
        cwd=root,
        capture_output=True,
        text=True,
        check=True,
    ).stdout.split("\0")
    return sorted(
        root / p
        for p in map(Path, filter(None, out))
        if is_candidate(p) and (root / p).is_file()
    )


def stamp(path: Path) -> bool:
    """Insert or repair the header and report whether the file changed."""
    style = comment_style(path)
    if style is None:
        return False
    header, marker = style

    text = path.read_text()
    # The kernel requires the shebang on the first line.
    prefix = ""
    if text.startswith("#!"):
        shebang, _, text = text.partition("\n")
        prefix = f"{shebang}\n"

    lines = text.split("\n")
    for i, line in enumerate(lines[:HEAD_LINES]):
        if not marker.match(line):
            continue
        if i + 1 < len(lines) and lines[i + 1].strip():
            lines.insert(i + 1, "")
            path.write_text(prefix + "\n".join(lines))
            return True
        return False

    path.write_text(f"{prefix}{header}\n{text}" if text else f"{prefix}{header}")
    return True


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("root", type=Path, nargs="*", help="repo root(s) to stamp")
    ap.add_argument(
        "--check",
        action="store_true",
        help="report files missing a header, write nothing; exit 1 if any",
    )
    ap.add_argument(
        "--files",
        type=Path,
        nargs="*",
        help="check only these paths, skipping non-candidates (pre-commit "
        "hook); implies --check. Pass last, after every other flag",
    )
    ap.add_argument(
        "--fix",
        action="store_true",
        help="with --files: stamp the offenders instead of only naming them, "
        "and still exit 1 so the hook can ask for a re-stage",
    )
    args = ap.parse_args()

    if args.files is not None:
        if not args.files:
            ap.error("--files got no paths; pass them last, after every flag")
        bad = 0
        for path in args.files:
            if not is_candidate(path) or not path.is_file():
                continue
            if defect := problem(path):
                print(f"{defect}: {path}")
                bad += 1
                if args.fix:
                    stamp(path)
        return 1 if bad else 0

    if not args.root:
        ap.error("give a repo root, or --files")

    missing = 0
    for base in args.root:
        root = base.resolve()
        changed = 0
        for path in targets(root):
            if args.check:
                if defect := problem(path):
                    print(f"{defect}: {path.relative_to(root)}")
                    missing += 1
            elif stamp(path):
                changed += 1
        if not args.check:
            print(f"{root.name}: stamped {changed} file(s)")
    return 1 if missing else 0


if __name__ == "__main__":
    sys.exit(main())
