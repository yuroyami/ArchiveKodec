#!/usr/bin/env python3
"""Bundle the npm subpaths with esbuild and Rollup and check what each bundle holds.

design/stage-9-release.md, D3: importing `archivekodec/zlib` alone bundles no ZIP or zstd code,
and importing two subpaths bundles the Kotlin runtime once. Each check runs with both bundlers,
and every bundle is also run in Node, so a missing import fails here rather than in an app.

The package is copied into a temporary consumer folder (no links), and the bundlers are
installed once, at pinned versions, into build/js.
"""
import argparse
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
LIBRARY = ROOT / "archivekodec/build/dist/js/productionLibrary"
TOOLS = ROOT / "build/js"
BUNDLERS = ("esbuild@0.25.0", "rollup@4.30.1", "@rollup/plugin-node-resolve@16.0.0")
sys.path.insert(0, str(ROOT / "integration-tests/js-consumer"))
from run import node, npm  # noqa: E402  (the same Node lookup as the consumer check)

# A string from the code of each module, as it appears in a bundle that includes the module.
MARKERS = {"zip": "ZIP: ", "zstd": "zstd: "}
# Each Kotlin class records its metadata through this one runtime function: twice means two runtimes.
RUNTIME = re.compile(r"function initMetadataForClass\w*\(")

CASES = {
    "zlib-alone": (
        'import { compress, decompress } from "archivekodec/zlib";\n'
        'const data = new Int8Array(1000).fill(7);\n'
        'if (decompress(compress(data, 9)).length !== 1000) throw new Error("zlib round trip");\n'
        'console.log("zlib-alone ok");\n'
    ),
    "zlib-and-zstd": (
        'import * as zlib from "archivekodec/zlib";\n'
        'import * as zstd from "archivekodec/zstd";\n'
        'const data = new Int8Array(1000).fill(7);\n'
        'if (zstd.decompress(zstd.compress(zlib.decompress(zlib.compress(data)))).length !== 1000) throw new Error("round trip");\n'
        'console.log("zlib-and-zstd ok");\n'
    ),
    "root": (
        'import { gzip, gunzip } from "archivekodec";\n'
        'if (gunzip(gzip(new Int8Array(10))).length !== 10) throw new Error("gzip round trip");\n'
        'console.log("root ok");\n'
    ),
}


def run(*args, cwd):
    subprocess.run([str(a) for a in args], cwd=cwd, check=True)


def bundle(executable, bundler, work, case):
    source = work / f"{case}.mjs"
    output = work / f"{case}.{bundler}.mjs"
    if bundler == "esbuild":
        run(TOOLS / "node_modules/esbuild/bin/esbuild", source, "--bundle", "--format=esm", "--platform=node",
            f"--outfile={output}", "--log-level=warning", cwd=work)
    else:
        config = work / "rollup.config.mjs"
        config.write_text(
            f'import {{ nodeResolve }} from "{(TOOLS / "node_modules/@rollup/plugin-node-resolve/dist/es/index.js").as_posix()}";\n'
            "export default { onwarn() {}, plugins: [nodeResolve()] };\n")
        run(executable, TOOLS / "node_modules/rollup/dist/bin/rollup", "-c", config, "-i", source, "-f", "es",
            "-o", output, "--silent", cwd=work)
    run(executable, output, cwd=work)
    return output.read_text()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-build", action="store_true")
    args = parser.parse_args()
    if not args.skip_build:
        run(sys.executable, ROOT / "scripts/js_package.py", cwd=ROOT)
    if not (LIBRARY / "package.json").is_file():
        raise RuntimeError(f"No npm package in {LIBRARY}")
    executable = node()
    if not all((TOOLS / "node_modules" / b.rsplit("@", 1)[0]).is_dir() for b in BUNDLERS):
        TOOLS.mkdir(parents=True, exist_ok=True)
        run(*npm(executable), "install", "--no-save", "--no-package-lock", "--prefix", TOOLS, *BUNDLERS, cwd=ROOT)
    failures = []
    with tempfile.TemporaryDirectory() as scratch:
        work = Path(scratch) / "consumer"
        shutil.copytree(LIBRARY, work / "node_modules/archivekodec", symlinks=False)
        for case, source in CASES.items():
            (work / f"{case}.mjs").write_text(source)
        for bundler in ("esbuild", "rollup"):
            sizes = {}
            for case in CASES:
                text = bundle(executable, bundler, work, case)
                sizes[case] = len(text.encode())
                runtimes = len(RUNTIME.findall(text))
                if runtimes != 1:
                    failures.append(f"{bundler} {case}: the Kotlin runtime appears {runtimes} times")
                if case == "zlib-alone":
                    for module, marker in MARKERS.items():
                        if marker in text:
                            failures.append(f"{bundler} zlib-alone: holds {module} code ({marker!r})")
            print(f"{bundler}: " + ", ".join(f"{case} {size // 1024} KiB" for case, size in sizes.items()), flush=True)
            if sizes["zlib-alone"] * 3 > sizes["root"]:
                failures.append(f"{bundler}: archivekodec/zlib bundles {sizes['zlib-alone']} bytes, over a third of the root's {sizes['root']}")
    if failures:
        raise RuntimeError("\n".join(failures))
    print("npm bundles: ok")


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
