package io.github.yuroyami.archivekodec

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Checks the core's packages against the module layout of design/stage-1-module-boundaries.md
 * (D5). Every package belongs to one future module; this fails when a package holds files of two
 * modules, or when a file names a declaration of a module its own module may not use. The check
 * reads imports and qualified names, which is how every cross-package reference is written here.
 */
class ModuleMapTest {
    @Test
    fun packagesFollowTheModuleMap() {
        val files = sourceRoot().listFiles { file -> file.isDirectory && file.name.startsWith("src") }!!
            .flatMap { set -> set.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        assertTrue(files.size > 100, "found only ${files.size} sources")

        val packageOf = files.associateWith { file -> PACKAGE.find(file.readText())?.groupValues?.get(1) ?: fail("no package in $file") }
        val declared = HashMap<String, String>()
        for (file in files) {
            val pkg = packageOf.getValue(file)
            for (match in DECLARATION.findAll(file.readText())) {
                if ("private" in match.groupValues[1].split(' ')) continue
                declared.putIfAbsent("$pkg.${match.groupValues[2]}", moduleOf(pkg))
            }
        }

        val failures = sortedSetOf<String>()
        val modulesByPackage = HashMap<String, MutableSet<String>>()
        for (file in files) {
            val pkg = packageOf.getValue(file)
            val module = moduleOf(pkg)
            modulesByPackage.getOrPut(pkg) { HashSet() } += module
            val allowed = closure(module)
            val code = file.readText().replace(BLOCK_COMMENT, "").replace(LINE_COMMENT, "")
            for (reference in REFERENCE.findAll(code).map { it.value }.toSet()) {
                val target = declared[reference] ?: continue
                if (target !in allowed) failures += "${file.relativeTo(sourceRoot())}: $module uses $reference from $target"
            }
        }
        for ((pkg, modules) in modulesByPackage) {
            if (modules.size > 1) failures += "package $pkg spans ${modules.sorted()}"
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n", "${failures.size} violation(s):\n"))
    }

    private fun sourceRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            for (candidate in listOf(File(dir, "archivekodec"), dir)) {
                if (File(candidate, "src/io/github/yuroyami/archivekodec/ArchiveKodec.kt").isFile) return candidate
            }
            dir = dir.parentFile
        }
        fail("cannot find archivekodec/src from ${System.getProperty("user.dir")}")
    }

    private companion object {
        const val ROOT = "io.github.yuroyami.archivekodec"

        /** Package, relative to [ROOT], to module. A package not listed belongs to its closest listed parent. */
        val PACKAGES = mapOf(
            "" to "umbrella",
            "base" to "base", "codec" to "base", "codec.huffman" to "base", "checksum" to "base",
            "security" to "base", "util" to "base", "crypto" to "base",
            "crypto.builtin" to "crypto-builtin",
            "codec.deflate" to "flate", "wrapper" to "flate",
            "codec.lzw" to "document", "codec.packbits" to "document", "codec.palmdoc" to "document", "codec.huffcdic" to "document",
            "codec.brotli" to "brotli", "codec.zstd" to "zstd", "codec.bzip2" to "bzip2", "codec.ppmd" to "ppmd", "codec.lzma" to "lzma",
            "codec.lz4" to "fast", "codec.snappy" to "fast", "codec.lzo" to "fast",
            "archive" to "archive-api",
            "archive.tar" to "unix", "archive.cpio" to "unix", "archive.ar" to "unix",
            "archive.zip" to "zip", "archive.sevenzip" to "sevenzip",
            "archive.rar" to "rar", "codec.rar" to "rar",
            "archive.iso" to "iso",
            "archive.cab" to "cab-wim", "archive.wim" to "cab-wim", "codec.lzx" to "cab-wim", "codec.xpress" to "cab-wim",
            "archive.squashfs" to "squashfs",
        )

        /** Module to the modules it may use, from the Stage 3 table. */
        val DEPENDS: Map<String, Set<String>> = mapOf(
            "base" to emptySet(),
            "flate" to setOf("base"),
            "document" to setOf("base"),
            // Brotli's static dictionary ships DEFLATE-packed.
            "brotli" to setOf("base", "flate"),
            "zstd" to setOf("base"),
            "bzip2" to setOf("base"),
            "ppmd" to setOf("base"),
            "lzma" to setOf("base"),
            "fast" to setOf("base"),
            "crypto-builtin" to setOf("base"),
            "archive-api" to setOf("base"),
            "unix" to setOf("archive-api"),
            "zip" to setOf("archive-api", "flate", "crypto-builtin"),
            "sevenzip" to setOf("archive-api", "lzma", "crypto-builtin"),
            // RAR 2.9 blocks may be PPMd var.H.
            "rar" to setOf("archive-api", "ppmd"),
            "iso" to setOf("archive-api"),
            "cab-wim" to setOf("archive-api", "flate"),
            "squashfs" to setOf("archive-api", "flate", "lzma", "fast", "zstd"),
        ).let { it + ("umbrella" to it.keys) }

        val PACKAGE = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        val DECLARATION = Regex(
            """^(?:@[\w.]+(?:\([^)\n]*\))?\s+)*((?:(?:public|internal|private|expect|actual|data|sealed|abstract|open|inline|value|annotation|enum|const|operator|infix|tailrec|suspend)\s+)*)(?:fun\s+interface|class|object|interface|typealias|fun|val|var)\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?(\w+)""",
            RegexOption.MULTILINE,
        )
        val REFERENCE = Regex("""\b${Regex.escape(ROOT)}(?:\.[a-z]\w*)*\.[A-Za-z]\w*""")
        val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
        val LINE_COMMENT = Regex("""//[^\n]*""")

        fun moduleOf(pkg: String): String {
            var relative = if (pkg == ROOT) "" else pkg.removePrefix("$ROOT.")
            while (relative !in PACKAGES) relative = relative.substringBeforeLast('.', "")
            return PACKAGES.getValue(relative)
        }

        fun closure(module: String): Set<String> {
            val seen = hashSetOf(module)
            val todo = ArrayDeque(listOf(module))
            while (todo.isNotEmpty()) for (dependency in DEPENDS.getValue(todo.removeFirst())) if (seen.add(dependency)) todo += dependency
            return seen
        }
    }
}
