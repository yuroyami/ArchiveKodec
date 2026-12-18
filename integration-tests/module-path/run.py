#!/usr/bin/env python3
"""Start Java with every published jar on the module path, the way a Java module path consumer does.

Every published module (`scripts/modules.py --published`: the core, the modules split from it, io and crypto) goes on
the path, with the Kotlin standard library and the kotlinx-io and coroutines jars io requires. Java refuses to start
when two modules hold the same package, and ModulePathCheck checks each named module from the manifest. Run
`./kotlin build -p jvm` first: this script reads the jars that it writes.
"""
import importlib.util
import glob
from pathlib import Path
import re
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[2]


def _modules():
    """scripts/modules.py, which reads the module manifest, modules.toml."""
    spec = importlib.util.spec_from_file_location("modules", ROOT / "scripts/modules.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


HERE = Path(__file__).resolve().parent
CACHE = Path.home() / ("Library/Caches/JetBrains/Kotlin" if sys.platform == "darwin" else ".cache/JetBrains/Kotlin")
MANIFEST = _modules()
MODULES = MANIFEST.jvm_published()
JARS = [ROOT / f"build/tasks/_{module}_jarJvm/{module}-jvm.jar" for module in MODULES]


def kotlin_version():
    text = (ROOT / "library.module-template.yaml").read_text()
    return re.search(r"(?m)^\s+version:\s*([0-9][^\s#]*)\s*(?:#.*)?$", text.split("kotlin:", 1)[1]).group(1)


def java():
    """The JDK that the Kotlin Toolchain downloaded, else java from PATH. The check needs Java 11 or later."""
    downloaded = sorted(glob.glob(str(CACHE / "extract.cache/*OpenJDK*/*/bin/java")) +
                        glob.glob(str(CACHE / "extract.cache/*OpenJDK*/*/Contents/Home/bin/java")))
    if downloaded:
        return downloaded[-1]
    found = shutil.which("java")
    if found:
        return found
    raise RuntimeError(f"No java executable in {CACHE} or on PATH")


def library_jars():
    """The Kotlin standard library and the kotlinx jars archivekodec-io requires, from the toolchain's cache."""
    versions = (ROOT / "libs.versions.toml").read_text()
    io = re.search(r'kotlinxIo = "([^"]+)"', versions).group(1)
    coroutines = re.search(r'kotlinxCoroutines = "([^"]+)"', versions).group(1)
    stdlib = kotlin_version()
    m2 = CACHE / ".m2.cache"
    return [
        m2 / f"org/jetbrains/kotlin/kotlin-stdlib/{stdlib}/kotlin-stdlib-{stdlib}.jar",
        m2 / f"org/jetbrains/kotlinx/kotlinx-io-core-jvm/{io}/kotlinx-io-core-jvm-{io}.jar",
        m2 / f"org/jetbrains/kotlinx/kotlinx-io-bytestring-jvm/{io}/kotlinx-io-bytestring-jvm-{io}.jar",
        m2 / f"org/jetbrains/kotlinx/kotlinx-coroutines-core-jvm/{coroutines}/kotlinx-coroutines-core-jvm-{coroutines}.jar",
    ]


def main():
    jars = JARS + library_jars()
    for jar in jars:
        if not jar.is_file():
            raise RuntimeError(f"Missing {jar}. Run `./kotlin build -p jvm` first.")
    names = MANIFEST.jvm_names()
    # The named modules the check expects: the core, each module split from it, and io. The crypto
    # jar has no descriptor, so it is an automatic module.
    expected = [names[module] for module in MANIFEST.core()] + ["io.github.yuroyami.archivekodec.io"]
    separator = ";" if sys.platform == "win32" else ":"
    command = [java(), "--module-path", separator.join(str(jar) for jar in jars), "--add-modules", "ALL-MODULE-PATH",
               str(HERE / "ModulePathCheck.java"), *expected]
    print(f"Running java --module-path <{len(jars)} jars> ModulePathCheck.java", flush=True)
    subprocess.run(command, cwd=ROOT, check=True)


if __name__ == "__main__":
    try:
        main()
    except (subprocess.CalledProcessError, RuntimeError) as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
