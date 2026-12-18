#!/usr/bin/env python3
"""Build the published JVM jars twice from clean checkouts and compare them (design/stage-8-hardening.md D6).

    python3 scripts/reproducible.py [--revision HEAD] [--keep]

Each build runs in its own `git worktree` of the revision, so nothing of the working tree or an
earlier build reaches it. Every published module's jar must come out byte for byte the same; a
difference names the jar and the entries that differ, and fails.
"""
import argparse
import hashlib
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import modules  # noqa: E402

ROOT = modules.ROOT


def build(checkout, names):
    kotlin = checkout / ("kotlin.bat" if sys.platform == "win32" else "kotlin")
    subprocess.run([str(kotlin), "task", *(f":{name}:jarJvm" for name in names)], cwd=checkout, check=True)
    return {name: checkout / f"build/tasks/_{name}_jarJvm/{name}-jvm.jar" for name in names}


def entries(jar):
    with zipfile.ZipFile(jar) as archive:
        return {info.filename: (info.date_time, hashlib.sha256(archive.read(info)).hexdigest()) for info in archive.infolist()}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--revision", default="HEAD")
    parser.add_argument("--keep", action="store_true", help="keep the two worktrees for a look")
    args = parser.parse_args()
    names = modules.jvm_published()
    base = Path(tempfile.mkdtemp(prefix="archivekodec-reproducible-"))
    trees = [base / "first", base / "second"]
    try:
        jars = []
        for tree in trees:
            subprocess.run(["git", "worktree", "add", "--detach", str(tree), args.revision], cwd=ROOT, check=True)
            jars.append(build(tree, names))
        differ = []
        for name in names:
            first, second = jars[0][name], jars[1][name]
            if first.read_bytes() == second.read_bytes():
                continue
            a, b = entries(first), entries(second)
            changed = sorted(n for n in a.keys() | b.keys() if a.get(n) != b.get(n))
            differ.append(f"{name}: {', '.join(changed[:5]) or 'entry order or metadata'}" + (" ..." if len(changed) > 5 else ""))
        if differ:
            print("Not reproducible:\n  " + "\n  ".join(differ), file=sys.stderr)
            sys.exit(1)
        print(f"Reproducible: {len(names)} jars, byte for byte, at {args.revision}")
    finally:
        if not args.keep:
            # git removes its own worktrees without following links out of them.
            for tree in trees:
                if tree.exists():
                    subprocess.run(["git", "worktree", "remove", "--force", str(tree)], cwd=ROOT, check=False)
            subprocess.run(["git", "worktree", "prune"], cwd=ROOT, check=False)
            if not any(base.iterdir()):
                base.rmdir()


if __name__ == "__main__":
    main()
