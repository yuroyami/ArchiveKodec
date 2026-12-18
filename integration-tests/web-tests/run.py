#!/usr/bin/env python3
"""Run the JS, wasmJs and wasmWasi tests in Node, or the JS and wasmJs tests in headless Chromium.

`./kotlin test` cannot run JS and wasmWasi tests, and it gives the wasmJs tests of a module 30 seconds in all in
headless Chrome, which CI's runner did not always finish archivekodec in. This script links the tests with the
toolchain, then runs them: JS through runner.mjs, and wasmJs and wasmWasi through the test entry point that the
module exports.

With --browser it runs the core's JS and wasmJs tests in headless Chromium instead, through Playwright
(browser.mjs drives browser.html over a local HTTP server), with no 30-second limit: browsers have their own
typed arrays, BigInt and WebAssembly engines, which Node shares with no browser but Chrome's.
"""
import functools
import http.server
import os
import tempfile
import threading
import argparse
import glob
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]
HERE = Path(__file__).resolve().parent
MODULES = ("archivekodec", "archivekodec-io")
# The JavaScript facade builds for Kotlin/JS only.
JS_ONLY_MODULES = ("archivekodec-js", "archivekodec-accel-node")
ARTIFACTS = ROOT / "build/artifacts/CompiledWebArtifact"
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")


def node():
    """Node from PATH, else the one the Kotlin Toolchain downloaded."""
    found = shutil.which("node")
    if found:
        return found
    downloaded = sorted(glob.glob(str(CACHE / "extract.cache/*node-v*/bin/node")))
    if downloaded:
        return downloaded[-1]
    raise RuntimeError(f"No node executable on PATH or in {CACHE}")


def run(*args, capture=False):
    print("Running " + " ".join(str(a) for a in args[:3]) + (" ..." if len(args) > 3 else ""), flush=True)
    result = subprocess.run([str(a) for a in args], cwd=ROOT, text=True, check=not capture,
                            stdout=subprocess.PIPE if capture else None, stderr=subprocess.STDOUT if capture else None)
    return result


def kotlin(*args):
    run(ROOT / ("kotlin.bat" if sys.platform == "win32" else "kotlin"), *args)


def js_tests(module, executable):
    kotlin("task", f":{module}:linkJsTest")
    entry = ARTIFACTS / f"{module}jsTestrelease/kotlin-output/{module}_test.mjs"
    run(executable, HERE / "runner.mjs", entry)


def wasm_tests(module, executable, platform):
    task = platform[0].upper() + platform[1:]
    kotlin("task", f":{module}:link{task}TestDebug")
    entry = ARTIFACTS / f"{module}{platform}Testdebug/kotlin-output/{module}_test.mjs"
    script = f"const tests = await import({entry.as_uri()!r}); tests.startUnitTests();"
    result = run(executable, "--input-type=module", "-e", script, capture=True)
    # kotlin-test for Wasm reports in the TeamCity service message format.
    output = result.stdout
    finished = len(re.findall(r"##teamcity\[testFinished ", output))
    failed = re.findall(r"##teamcity\[testFailed name='([^']*)'", output)
    ignored = len(re.findall(r"##teamcity\[testIgnored ", output))
    for name in failed:
        print(f"Failed {name}", flush=True)
    print(f"{module} {platform}: {finished - len(failed)} passed, {len(failed)} failed, {ignored} ignored", flush=True)
    if result.returncode != 0 or failed or finished == 0:
        print(output[-4000:], flush=True)
        raise RuntimeError(f"{platform} tests of {module} failed")


# Only the core: archivekodec-io reads and writes files, which a browser page cannot.
BROWSER_MODULES = ("archivekodec",)


def browser_tests(executable, platforms):
    links = {"js": [], "wasmJs": []}
    for module in BROWSER_MODULES:
        if "js" in platforms:
            links["js"].append((module, f":{module}:linkJsTest", f"{module}jsTestrelease/kotlin-output/{module}_test.mjs"))
        if "wasmJs" in platforms:
            links["wasmJs"].append((module, f":{module}:linkWasmJsTestDebug", f"{module}wasmJsTestdebug/kotlin-output/{module}_test.mjs"))
    tasks = [task for entries in links.values() for _, task, _ in entries]
    if tasks:
        kotlin("task", *tasks)
    with tempfile.TemporaryDirectory() as served:
        # The page and the linked modules under one origin, as module imports require.
        os.symlink(HERE / "browser.html", Path(served) / "browser.html")
        os.symlink(ARTIFACTS, Path(served) / "artifacts")
        handler = functools.partial(QuietHandler, directory=served)
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{server.server_address[1]}"
        failed = []
        try:
            for platform, entries in links.items():
                for module, _, path in entries:
                    print(f"{module} {platform} in Chromium:", flush=True)
                    kind = "js" if platform == "js" else "wasm"
                    result = run(executable, HERE / "browser.mjs", base, kind, f"artifacts/{path}", capture=True)
                    print(result.stdout[-6000:] if result.returncode else result.stdout.strip().splitlines()[-1], flush=True)
                    if result.returncode != 0:
                        failed.append(f"{module} {platform}")
        finally:
            server.shutdown()
    if failed:
        raise RuntimeError("browser tests failed: " + ", ".join(failed))


class QuietHandler(http.server.SimpleHTTPRequestHandler):
    extensions_map = {**http.server.SimpleHTTPRequestHandler.extensions_map,
                      ".mjs": "text/javascript", ".wasm": "application/wasm"}

    def log_message(self, format, *args):
        pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--browser", action="store_true", help="run the core's JS and wasmJs tests in headless Chromium")
    parser.add_argument("--platform", choices=("js", "wasmJs", "wasmWasi"), action="append",
                        help="run one platform; repeat it for more (default: all three)")
    args = parser.parse_args()
    executable = node()
    if args.browser:
        browser_tests(executable, args.platform or ["js", "wasmJs"])
        return
    platforms = args.platform or ["js", "wasmJs", "wasmWasi"]
    for module in MODULES:
        if "js" in platforms:
            js_tests(module, executable)
        for platform in ("wasmJs", "wasmWasi"):
            if platform in platforms:
                wasm_tests(module, executable, platform)
    if "js" in platforms:
        for module in JS_ONLY_MODULES:
            js_tests(module, executable)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError, OSError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
