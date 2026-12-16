package io.github.yuroyami.archivekodec

import java.io.File
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.fail

/**
 * Writes docs/compliance.md from the feature table and the [Feature] marks on the tests
 * (design/stage-1-measurement.md, S5), and fails when the committed file differs. Run it with
 * ARCHIVEKODEC_COMPLIANCE_WRITE=1 to write the file instead.
 */
class ComplianceMatrixTest {
    private class Row(val format: String, val feature: String, val description: String)

    private class Mark(val feature: Feature, val test: String)

    @Test
    fun theCommittedMatrixMatchesTheTests() {
        val rows = features()
        val marks = marks()
        val known = rows.map { it.format to it.feature }.toSet()
        val problems = mutableListOf<String>()
        for (mark in marks) {
            if (mark.feature.format to mark.feature.feature !in known) {
                problems += "${mark.test} marks ${mark.feature.format}/${mark.feature.feature}, which features.tsv does not list"
            }
        }
        val byFeature = marks.groupBy { it.feature.format to it.feature.feature }
        for ((key, group) in byFeature) {
            if (group.map { it.feature.support }.distinct().size > 1) {
                problems += "${key.first}/${key.second} is both accepted and refused: " + group.joinToString { "${it.test} (${it.feature.support})" }
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))

        val text = render(rows, byFeature)
        val target = File(root(), "docs/compliance.md")
        if (System.getenv("ARCHIVEKODEC_COMPLIANCE_WRITE") == "1") {
            target.writeText(text)
            return
        }
        if (!target.exists() || target.readText() != text) {
            fail("docs/compliance.md is out of date; run ARCHIVEKODEC_COMPLIANCE_WRITE=1 ./kotlin test -m archivekodec -p jvm " +
                "--include-classes 'io.github.yuroyami.archivekodec.ComplianceMatrixTest' and commit the result")
        }
    }

    private fun render(rows: List<Row>, marks: Map<Pair<String, String>, List<Mark>>): String {
        val formats = rows.map { it.format }.distinct()
        fun status(row: Row): String = marks[row.format to row.feature]?.first()?.feature?.support?.name ?: "Untested"
        val out = StringBuilder()
        out.append("# Compliance matrix\n\n")
        out.append("Each row is a format feature and what the tests show about it: **Accepted** when a test\n")
        out.append("checks that it reads or writes correctly, **Refused** when a test checks that ArchiveKodec\n")
        out.append("throws an `ArchiveException` for it, and **Untested** when no test checks it yet.\n")
        out.append("Generated from the tests' `@Feature` marks by `ComplianceMatrixTest`; do not edit by hand.\n\n")
        out.append("| Format | Accepted | Refused | Untested |\n| --- | ---: | ---: | ---: |\n")
        for (format in formats) {
            val statuses = rows.filter { it.format == format }.map(::status)
            out.append("| [$format](#${anchor(format)}) | ${statuses.count { it == "Accepted" }} | ${statuses.count { it == "Refused" }} | ${statuses.count { it == "Untested" }} |\n")
        }
        for (format in formats) {
            out.append("\n## $format\n\n| Feature | Status | Tests |\n| --- | --- | --- |\n")
            for (row in rows.filter { it.format == format }) {
                val tests = marks[row.format to row.feature].orEmpty().map { it.test }.distinct().sorted()
                val shown = tests.take(3).joinToString(", ") { "`$it`" } + if (tests.size > 3) ", and ${tests.size - 3} more" else ""
                out.append("| ${row.description} | ${status(row)} | $shown |\n")
            }
        }
        return out.toString()
    }

    private fun anchor(format: String) = format.lowercase().filter { it.isLetterOrDigit() || it == '-' }

    private fun features(): List<Row> {
        val text = javaClass.classLoader.getResource("compliance/features.tsv")!!.readText()
        val rows = text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { line ->
            val cells = line.split('\t')
            check(cells.size == 3) { "features.tsv: not three tab-separated cells: $line" }
            Row(cells[0], cells[1], cells[2])
        }
        val duplicates = rows.groupBy { it.format to it.feature }.filterValues { it.size > 1 }.keys
        check(duplicates.isEmpty()) { "features.tsv lists these twice: $duplicates" }
        return rows
    }

    /** Every [Feature] on a method of a test class compiled beside this one. */
    private fun marks(): List<Mark> {
        val location = File(ComplianceMatrixTest::class.java.protectionDomain.codeSource.location.toURI())
        val names = if (location.isDirectory) {
            location.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(location).invariantSeparatorsPath }.toList()
        } else {
            JarFile(location).use { jar -> jar.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toList() }
        }
        val marks = mutableListOf<Mark>()
        for (name in names) {
            if ('$' in name.substringAfterLast('/')) continue
            val type = try {
                Class.forName(name.removeSuffix(".class").replace('/', '.'), false, javaClass.classLoader)
            } catch (_: Throwable) {
                continue
            }
            for (method in type.declaredMethods) {
                for (feature in method.getAnnotationsByType(Feature::class.java)) {
                    marks += Mark(feature, "${type.simpleName}.${method.name}")
                }
            }
        }
        check(marks.isNotEmpty()) { "No @Feature marks found under $location" }
        return marks
    }

    private fun root(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "project.yaml").exists()) dir = dir.parentFile
        return dir ?: error("No project.yaml above ${File("").absolutePath}")
    }
}
