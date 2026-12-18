package io.github.yuroyami.archivekodec.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PortableNamesTest {
    @Test
    fun ordinaryNamesArePortable() {
        for (name in listOf("a.txt", "docs/readme.md", "con1.txt", "console", "COM0", "nul_", "x".repeat(255), "é".repeat(127))) {
            assertNull(PortableNames.problem(name), name)
            assertEquals(name, PortableNames.escape(name))
        }
    }

    @Test
    fun windowsProblemsAreNamed() {
        for (name in listOf("a<b", "a>b", "a:b", "a\"b", "a|b", "a?b", "a*b", "a\u0001b", "dir./x", "x ", "CON", "con.txt", "Aux.tar.gz",
            "nul .txt", "COM1", "lpt9.log", "COM\u00B9", "CONIN$", "a/PRN/b", "x".repeat(256))) {
            assertNotNull(PortableNames.problem(name), name)
            assertFalse(PortableNames.isPortable(name), name)
        }
    }

    @Test
    fun escapingMakesNamesPortable() {
        assertEquals("a_b_c", PortableNames.escape("a:b?c"))
        assertEquals("_con.txt", PortableNames.escape("con.txt"))
        assertEquals("dir_/x_", PortableNames.escape("dir./x "))
        assertEquals("a/_PRN/b", PortableNames.escape("a/PRN/b"))
        for (name in listOf("a:b?c", "con.txt", "dir./x ", "a/PRN/b", "COM\u00B2.x")) assertTrue(PortableNames.isPortable(PortableNames.escape(name)), name)
    }
}
