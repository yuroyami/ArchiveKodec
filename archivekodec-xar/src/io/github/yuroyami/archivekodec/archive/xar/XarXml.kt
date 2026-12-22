package io.github.yuroyami.archivekodec.archive.xar

import io.github.yuroyami.archivekodec.base.ArchiveFormatException
import io.github.yuroyami.archivekodec.security.DecompressionBombException

/** One element of a parsed XML document: its name, attributes, child elements and own text. */
internal class XmlElement(val name: String, val attributes: Map<String, String>) {
    // Most elements of a table of contents have either text or children, so neither is made up front.
    private var ownChildren: ArrayList<XmlElement>? = null
    private var firstText: String? = null
    private var moreText: StringBuilder? = null

    val children: List<XmlElement> get() = ownChildren ?: emptyList()
    val text: String get() = moreText?.toString() ?: firstText ?: ""

    fun add(child: XmlElement) {
        (ownChildren ?: ArrayList<XmlElement>(4).also { ownChildren = it }).add(child)
    }

    fun appendText(s: CharSequence) {
        val first = firstText
        if (first == null) { firstText = s.toString(); return }
        (moreText ?: StringBuilder(first).also { moreText = it }).append(s)
    }

    fun child(name: String): XmlElement? = children.firstOrNull { it.name == name }

    fun childText(name: String): String? = child(name)?.text?.trim()
}

/**
 * A small, non-validating XML parser for XAR tables of contents: elements, attributes, text,
 * the five predefined entities and character references, CDATA, comments, processing
 * instructions and a DOCTYPE without an internal subset. Namespaces are kept in the names as
 * written. It uses no recursion, refuses more than [maxDepth] open elements, and charges
 * every element, attribute and text run to [maxMemory], so a short document cannot build a
 * tree far larger than itself.
 */
internal class XarXml(private val text: String, private val maxDepth: Int = 4096, private val maxMemory: Long = Long.MAX_VALUE) {
    private var p = 0
    private var charged = 0L
    private val names = HashMap<String, String>()

    private fun charge(bytes: Long) {
        charged += bytes
        if (charged > maxMemory) {
            throw DecompressionBombException("XAR: the parsed table of contents exceeds the decoder memory limit $maxMemory B")
        }
    }

    /** One shared copy of each distinct element and attribute name. */
    private fun interned(name: String): String = names.getOrPut(name) { charge(NAME_COST + 2L * name.length); name }

    private fun fail(message: String): Nothing = throw ArchiveFormatException("XAR: table of contents is not well-formed XML: $message at character $p")

    fun parse(): XmlElement {
        val stack = ArrayList<XmlElement>()
        var root: XmlElement? = null
        while (p < text.length) {
            val c = text[p]
            if (c != '<') {
                val end = text.indexOf('<', p).let { if (it < 0) text.length else it }
                val top = stack.lastOrNull()
                if (top != null) {
                    charge(TEXT_COST + 2L * (end - p))
                    top.appendText(decodeEntities(p, end))
                }
                else if (text.substring(p, end).isNotBlank()) fail("text outside the root element")
                p = end
                continue
            }
            when {
                text.startsWith("<!--", p) -> {
                    val end = text.indexOf("-->", p + 4)
                    if (end < 0) fail("unterminated comment")
                    p = end + 3
                }
                text.startsWith("<![CDATA[", p) -> {
                    val end = text.indexOf("]]>", p + 9)
                    if (end < 0) fail("unterminated CDATA section")
                    val top = stack.lastOrNull() ?: fail("CDATA outside the root element")
                    charge(TEXT_COST + 2L * (end - p - 9))
                    top.appendText(text.substring(p + 9, end))
                    p = end + 3
                }
                text.startsWith("<?", p) -> {
                    val end = text.indexOf("?>", p + 2)
                    if (end < 0) fail("unterminated processing instruction")
                    p = end + 2
                }
                text.startsWith("<!", p) -> {
                    val end = text.indexOf('>', p)
                    if (end < 0) fail("unterminated declaration")
                    // Look for '[' only up to the '>': a scan of the rest of the text per declaration is quadratic.
                    for (i in p until end) if (text[i] == '[') fail("internal DTD subsets are not supported")
                    p = end + 1
                }
                text.startsWith("</", p) -> {
                    p += 2
                    val name = readName()
                    skipSpace()
                    if (p >= text.length || text[p] != '>') fail("malformed end tag")
                    p++
                    val top = stack.removeLastOrNull() ?: fail("end tag </$name> without a start tag")
                    if (top.name != name) fail("end tag </$name> does not close <${top.name}>")
                }
                else -> {
                    p++
                    val name = interned(readName())
                    charge(ELEMENT_COST)
                    var attributes: LinkedHashMap<String, String>? = null
                    var selfClosing = false
                    while (true) {
                        skipSpace()
                        if (p >= text.length) fail("unterminated start tag")
                        val ch = text[p]
                        if (ch == '>') { p++; break }
                        if (ch == '/') {
                            if (p + 1 >= text.length || text[p + 1] != '>') fail("malformed start tag")
                            p += 2
                            selfClosing = true
                            break
                        }
                        val attribute = interned(readName())
                        skipSpace()
                        if (p >= text.length || text[p] != '=') fail("attribute $attribute has no value")
                        p++
                        skipSpace()
                        if (p >= text.length || (text[p] != '"' && text[p] != '\'')) fail("attribute $attribute is not quoted")
                        val quote = text[p]
                        val end = text.indexOf(quote, p + 1)
                        if (end < 0) fail("unterminated attribute value")
                        charge(ATTRIBUTE_COST + 2L * (end - p - 1))
                        val all = attributes ?: LinkedHashMap<String, String>().also { attributes = it }
                        all[attribute] = decodeEntities(p + 1, end).toString()
                        p = end + 1
                    }
                    val element = XmlElement(name, attributes ?: emptyMap())
                    val parent = stack.lastOrNull()
                    if (parent != null) parent.add(element)
                    else if (root == null) root = element
                    else fail("a second root element")
                    if (!selfClosing) {
                        if (stack.size >= maxDepth) fail("elements nest deeper than $maxDepth")
                        stack.add(element)
                    }
                }
            }
        }
        if (stack.isNotEmpty()) fail("<${stack.last().name}> is not closed")
        return root ?: fail("no root element")
    }

    private fun skipSpace() {
        while (p < text.length && (text[p] == ' ' || text[p] == '\t' || text[p] == '\n' || text[p] == '\r')) p++
    }

    private fun readName(): String {
        val start = p
        while (p < text.length) {
            val c = text[p]
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '>' || c == '/' || c == '=' || c == '<' || c == '"' || c == '\'') break
            p++
        }
        if (p == start) fail("missing name")
        return text.substring(start, p)
    }

    private fun decodeEntities(from: Int, to: Int): CharSequence {
        // Search only [from, to): indexOf would scan the rest of the TOC for every text run.
        var amp = from
        while (amp < to && text[amp] != '&') amp++
        if (amp >= to) return text.subSequence(from, to)
        val out = StringBuilder(to - from)
        var i = from
        while (i < to) {
            val c = text[i]
            if (c != '&') { out.append(c); i++; continue }
            var semi = i + 1
            while (semi < to && semi - i <= 12 && text[semi] != ';') semi++
            if (semi >= to || text[semi] != ';') fail("unterminated entity reference")
            val ref = text.substring(i + 1, semi)
            when {
                ref == "lt" -> out.append('<')
                ref == "gt" -> out.append('>')
                ref == "amp" -> out.append('&')
                ref == "quot" -> out.append('"')
                ref == "apos" -> out.append('\'')
                ref.startsWith("#x") || ref.startsWith("#X") -> appendCodePoint(out, ref.substring(2).toIntOrNull(16))
                ref.startsWith("#") -> appendCodePoint(out, ref.substring(1).toIntOrNull())
                else -> fail("unknown entity &$ref;")
            }
            i = semi + 1
        }
        return out
    }

    private fun appendCodePoint(out: StringBuilder, code: Int?) {
        if (code == null || code < 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) fail("invalid character reference")
        if (code < 0x10000) {
            out.append(code.toChar())
        } else {
            val v = code - 0x10000
            out.append((0xD800 + (v shr 10)).toChar())
            out.append((0xDC00 + (v and 0x3FF)).toChar())
        }
    }

    private companion object {
        /** What one element, attribute, text run or distinct name takes in memory beside its characters, in bytes. */
        const val ELEMENT_COST = 128L
        const val ATTRIBUTE_COST = 128L
        const val TEXT_COST = 48L
        const val NAME_COST = 96L
    }
}
