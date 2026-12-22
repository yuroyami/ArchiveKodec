package io.github.yuroyami.archivekodec

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Checks the packages of the core and of the modules split from it against modules.toml, the module
 * manifest. Every package belongs to one future module; this fails when a package holds files of two
 * modules, when a file sits in the wrong artifact, or when a file names a declaration of a module its own module may not use. The check
 * reads imports and qualified names, which is how every cross-package reference is written here.
 */
class ModuleMapTest {
    @Test
    fun packagesFollowTheModuleMap() {
        val repository = repositoryRoot()
        val manifest = Manifest.read(File(repository, "modules.toml"))
        // Each artifact directory, with the modules whose packages it may hold. The core holds the
        // modules not split out yet.
        val artifacts = manifest.split.mapValues { (_, module) -> setOf(module) } +
            ("archivekodec" to (manifest.depends.keys - manifest.split.values.toSet()))
        val homeOf = HashMap<File, String>()
        val files = artifacts.keys.flatMap { artifact ->
            File(repository, artifact).listFiles { file -> file.isDirectory && file.name.startsWith("src") }.orEmpty()
                .flatMap { set -> set.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
                .onEach { homeOf[it] = artifact }
        }
        assertTrue(files.size > 100, "found only ${files.size} sources")

        val packageOf = files.associateWith { file -> PACKAGE.find(file.readText())?.groupValues?.get(1) ?: fail("no package in $file") }
        val declared = HashMap<String, String>()
        for (file in files) {
            val pkg = packageOf.getValue(file)
            for (match in DECLARATION.findAll(file.readText())) {
                if ("private" in match.groupValues[1].split(' ')) continue
                declared.putIfAbsent("$pkg.${match.groupValues[2]}", manifest.moduleOf(pkg))
            }
        }

        val failures = sortedSetOf<String>()
        val modulesByPackage = HashMap<String, MutableSet<String>>()
        for (file in files) {
            val pkg = packageOf.getValue(file)
            val module = manifest.moduleOf(pkg)
            val home = homeOf.getValue(file)
            if (module !in artifacts.getValue(home)) failures += "${file.relativeTo(repository)}: package $pkg belongs to $module, not $home"
            modulesByPackage.getOrPut(pkg) { HashSet() } += module
            val allowed = manifest.closure(module)
            val code = file.readText().replace(BLOCK_COMMENT, "").replace(LINE_COMMENT, "")
            for (reference in REFERENCE.findAll(code).map { it.value }.toSet()) {
                val target = declared[reference] ?: continue
                if (target !in allowed) failures += "${file.relativeTo(repository)}: $module uses $reference from $target"
            }
        }
        for ((pkg, modules) in modulesByPackage) {
            if (modules.size > 1) failures += "package $pkg spans ${modules.sorted()}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n", "${failures.size} violation(s):\n"))
    }

    /** An app with one format module and the file module ships no other format or codec (#307). */
    @Test
    fun theOptionalModulesBringInNoFormatAndNoCodec() {
        val repository = repositoryRoot()
        fun modulesOf(artifact: String, seen: MutableSet<String> = sortedSetOf()): Set<String> {
            if (!seen.add(artifact)) return seen
            // The dependencies block alone, not test-dependencies.
            val yaml = File(repository, "$artifact/module.yaml").readText()
            val block = Regex("(?ms)^dependencies:\\n(.*?)(?=^\\S|\\z)").find(yaml)?.groupValues?.get(1).orEmpty()
            for (match in Regex("""(?m)^\s+-\s+(?://|\.\./)([\w-]+)""").findAll(block)) modulesOf(match.groupValues[1], seen)
            return seen
        }
        assertEquals(setOf("archivekodec-archive-api", "archivekodec-base", "archivekodec-io"), modulesOf("archivekodec-io"))
        assertEquals(setOf("archivekodec-base", "archivekodec-crypto"), modulesOf("archivekodec-crypto"))
        val zipApp = modulesOf("archivekodec-zip") + modulesOf("archivekodec-io")
        assertTrue("archivekodec-flate" in zipApp, "$zipApp")
        for (other in listOf("archivekodec-sevenzip", "archivekodec-rar", "archivekodec-iso", "archivekodec")) assertTrue(other !in zipApp, "$zipApp")
    }

    private fun repositoryRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "archivekodec/src/io/github/yuroyami/archivekodec/ArchiveKodec.kt").isFile) return dir
            dir = dir.parentFile
        }
        fail("cannot find the repository from ${System.getProperty("user.dir")}")
    }

    private companion object {
        const val ROOT = Manifest.ROOT

        val PACKAGE = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        val DECLARATION = Regex(
            """^(?:@[\w.]+(?:\([^)\n]*\))?\s+)*((?:(?:public|internal|private|expect|actual|data|sealed|abstract|open|inline|value|annotation|enum|const|operator|infix|tailrec|suspend)\s+)*)(?:fun\s+interface|class|object|interface|typealias|fun|val|var)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)""",
            RegexOption.MULTILINE,
        )
        val REFERENCE = Regex("""\b${Regex.escape(ROOT)}(?:\.[a-z]\w*)*\.[A-Za-z]\w*""")
        val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
        val LINE_COMMENT = Regex("""//[^\n]*""")
    }
}

/**
 * The module manifest, modules.toml: the packages of each module, the modules it may use and, for
 * a split module, its directory. Reads the subset of TOML the manifest uses.
 */
internal class Manifest(private val tables: Map<String, Map<String, Any>>) {
    /** Artifact directory to the module it holds, for the modules split out of the umbrella. */
    val split: Map<String, String> = tables.mapNotNull { (name, keys) -> (keys["dir"] as String?)?.let { it to name } }.toMap()

    /** Module to the modules it may use. The umbrella may use every module. */
    val depends: Map<String, Set<String>> = tables.mapValues { (_, keys) -> list(keys, "depends").toSet() }
        .let { it + (UMBRELLA to (it.keys - UMBRELLA)) }

    /** Package, relative to the root package, to module. */
    val packages: Map<String, String> = buildMap {
        for ((name, keys) in tables) for (pkg in list(keys, "packages")) check(put(pkg, name) == null) { "package $pkg listed twice" }
    }

    fun moduleOf(pkg: String): String {
        var relative = if (pkg == ROOT) "" else pkg.removePrefix("$ROOT.")
        while (relative !in packages) relative = relative.substringBeforeLast('.', "")
        return packages.getValue(relative)
    }

    fun closure(module: String): Set<String> {
        val seen = hashSetOf(module)
        val todo = ArrayDeque(listOf(module))
        while (todo.isNotEmpty()) for (dependency in depends.getValue(todo.removeFirst())) if (seen.add(dependency)) todo += dependency
        return seen
    }

    private fun list(keys: Map<String, Any>, key: String): List<String> {
        @Suppress("UNCHECKED_CAST")
        return (keys[key] ?: emptyList<String>()) as List<String>
    }

    companion object {
        const val ROOT = "io.github.yuroyami.archivekodec"
        const val UMBRELLA = "umbrella"
        private val TABLE = Regex("""^\[([\w-]+)]$""")
        private val ENTRY = Regex("""^([\w-]+)\s*=\s*(.+)$""")
        private val STRING = Regex(""""((?:[^"\\]|\\.)*)"""")

        fun read(file: File): Manifest {
            val tables = LinkedHashMap<String, MutableMap<String, Any>>()
            var current: MutableMap<String, Any>? = null
            for ((index, raw) in file.readLines().withIndex()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val table = TABLE.matchEntire(line)
                val entry = ENTRY.matchEntire(line)
                when {
                    table != null -> current = tables.getOrPut(table.groupValues[1]) { LinkedHashMap() }
                    entry != null -> {
                        val value = entry.groupValues[2]
                        val into = current ?: fail("modules.toml:${index + 1}: key outside a table")
                        into[entry.groupValues[1]] = if (value.startsWith("[")) {
                            STRING.findAll(value).map { it.groupValues[1] }.toList()
                        } else {
                            STRING.matchEntire(value)?.groupValues?.get(1) ?: fail("modules.toml:${index + 1}: not a string: $value")
                        }
                    }
                    else -> fail("modules.toml:${index + 1}: cannot read $line")
                }
            }
            return Manifest(tables)
        }
    }
}
