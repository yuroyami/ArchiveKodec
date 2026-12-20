#!/usr/bin/env python3
"""Assemble the JavaScript and TypeScript distribution of the core module.

The Kotlin Toolchain links JavaScript only for apps, so the archivekodec-js app holds the
@JsExport facade over the core and links it. This script copies that output to archivekodec/build/dist/js/productionLibrary/ and adds
the entry files and the package.json that the Kotlin Gradle plugin wrote before:

  ArchiveKodec-KMP-archivekodec.mjs    the ES module to import, `archivekodec`
  ArchiveKodec-KMP-archivekodec.d.mts  its TypeScript declarations
  <name>.mjs, <name>.d.mts             each subpath, `archivekodec/<name>`

The subpaths are the `npm` names of modules.toml. Kotlin/JS writes one ES module per source
file, so a subpath's entry, which re-exports archivekodec-js/src/subpaths/<name>.kt, imports
only that file's module and what it uses, never the umbrella (design/stage-9-release.md, D3).
"""
import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tomllib

ROOT = Path(__file__).resolve().parents[1]
LINKED = ROOT / "build/artifacts/CompiledWebArtifact/archivekodec-jsjsrelease/kotlin-output"
OUTPUT = ROOT / "archivekodec/build/dist/js/productionLibrary"
NAME = "ArchiveKodec-KMP-archivekodec"
# The npm package name. npm refuses capitals in the names of new packages.
PACKAGE = "archivekodec"
# The linked module that holds the @JsExport facade, and the app's entry file, which only runs its empty main.
LIBRARY = "kotlin_archivekodec_js"
APP_FILES = ("archivekodec-js.mjs",)


FACADES = "io/github/yuroyami/archivekodec/js"


def subpaths():
    """Each npm subpath of modules.toml, with the module that holds it."""
    with (ROOT / "modules.toml").open("rb") as handle:
        manifest = tomllib.load(handle)
    found = {}
    for module, keys in manifest.items():
        for name in keys.get("npm", []):
            if name in found:
                raise RuntimeError(f"modules.toml: npm subpath {name} is listed by {found[name]} and {module}")
            found[name] = module
    return found


def facade_package(name):
    """The Kotlin package of subpath [name]'s facade: its name, spelled as a Kotlin identifier."""
    return {"7z": "sevenzip"}.get(name, name)


SHARED_TYPES = ("Archive", "Entry", "ZipMember")


def fix_declarations(facades):
    """Make each facade's per-file declarations a module TypeScript accepts on its own.

    The linker writes one .d.mts per file, without imports of the types other files declare,
    and with helper types (Nullable, KtSingleton) that a .d.mts without `export {}` exports.
    """
    shared = facades / "Archive.export.d.mts"
    for file in facades.rglob("*.export.d.mts"):
        text = file.read_text()
        used = [t for t in SHARED_TYPES if file != shared and re.search(rf"\b{t}\b", text)]
        if used:
            path = Path(*[".."] * len(file.parent.relative_to(facades).parts), "Archive.export.mjs").as_posix()
            text = f"import type {{ {', '.join(used)} }} from '{path if path.startswith('.') else './' + path}';\n" + text
        if "export {};" not in text:
            text += "\nexport {};\n"
        file.write_text(text)


def entry(files):
    return "".join(f"export * from './{f.relative_to(OUTPUT).as_posix().removesuffix('.d.mts')}.mjs';\n" for f in files)


def version():
    text = (ROOT / "library.module-template.yaml").read_text()
    publishing = text.split("publishing:", 1)[1]
    return re.search(r"(?m)^\s+version:\s*([^\s#]+)", publishing).group(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-build", action="store_true", help="use the existing link output")
    args = parser.parse_args()
    if not args.skip_build:
        kotlin = ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin")
        subprocess.run([str(kotlin), "task", ":archivekodec-js:linkJs"], cwd=ROOT, check=True)
    if not (LINKED / LIBRARY).is_dir():
        raise RuntimeError(f"No linked library at {LINKED / LIBRARY}. Run without --skip-build.")
    shutil.rmtree(OUTPUT, ignore_errors=True)
    shutil.copytree(LINKED, OUTPUT, ignore=lambda folder, names: [n for n in names if Path(folder) == LINKED and n in APP_FILES])
    # The root entry re-exports the root package's files; each subpath, its own package's.
    facades = OUTPUT / LIBRARY / FACADES
    fix_declarations(facades)
    declarations = sorted(facades.glob("*.export.d.mts"))
    if not declarations:
        raise RuntimeError(f"No TypeScript declarations in {facades}")
    (OUTPUT / f"{NAME}.mjs").write_text(entry(declarations))
    (OUTPUT / f"{NAME}.d.mts").write_text(entry(declarations))
    exports = {".": {"types": f"./{NAME}.d.mts", "import": f"./{NAME}.mjs"}}
    for name in sorted(subpaths()):
        files = sorted((facades / "subpath" / facade_package(name)).glob("*.export.d.mts"))
        if not files:
            raise RuntimeError(f"No facade for the npm subpath {name} in {facades / 'subpath' / facade_package(name)}")
        # An archive subpath also exports Archive, Entry and ZipMember, which its functions take and return.
        if (ROOT / f"archivekodec-js/src/subpaths/{facade_package(name)}.kt").read_text().count("js.Archive"):
            files.append(facades / "Archive.export.d.mts")
        (OUTPUT / f"{name}.mjs").write_text(entry(files))
        (OUTPUT / f"{name}.d.mts").write_text(entry(files))
        exports[f"./{name}"] = {"types": f"./{name}.d.mts", "import": f"./{name}.mjs"}
    if not re.fullmatch(r"(@[a-z0-9-~][a-z0-9-._~]*/)?[a-z0-9-~][a-z0-9-._~]*", PACKAGE) or len(PACKAGE) > 214:
        raise RuntimeError(f"{PACKAGE} is not a valid npm package name")
    # The licences of the code NOTICE records go with every copy, so the package carries both texts.
    for text in ("LICENSE", "NOTICE", "README.md"):
        shutil.copyfile(ROOT / text, OUTPUT / text)
    package = {"name": PACKAGE, "version": version(),
               "description": "Archive and compression formats in pure Kotlin, compiled to JavaScript: zip, 7z, tar, rar, gzip, zstd, brotli, xz and more.",
               "license": "Apache-2.0", "homepage": "https://yuroyami.github.io/ArchiveKodec/",
               "repository": {"type": "git", "url": "git+https://github.com/yuroyami/ArchiveKodec.git"},
               "bugs": {"url": "https://github.com/yuroyami/ArchiveKodec/issues"},
               "type": "module", "main": f"{NAME}.mjs", "types": f"{NAME}.d.mts",
               "exports": exports}
    (OUTPUT / "package.json").write_text(json.dumps(package, indent=2) + "\n")
    print(f"Wrote {OUTPUT.relative_to(ROOT)}", flush=True)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
