package dev.cinemaengine.provider.dlna

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Small DOM helpers. Elements are matched by local name, ignoring namespace prefixes, because
 * real DLNA servers are inconsistent with namespaces. Documents come from the network, so DTDs
 * and external entities are disabled where the platform parser allows it.
 */
internal object Xml {
    fun parse(text: String): Document = parse(text.toByteArray(Charsets.UTF_8))

    fun parse(bytes: ByteArray): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { f.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { f.isExpandEntityReferences = false }
        return f.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    fun localName(n: Node): String = n.localName ?: n.nodeName.substringAfter(':')

    fun children(e: Element, name: String? = null): List<Element> {
        val out = mutableListOf<Element>()
        val nodes = e.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n is Element && (name == null || localName(n).equals(name, ignoreCase = true))) out += n
        }
        return out
    }

    fun child(e: Element, name: String): Element? = children(e, name).firstOrNull()

    fun text(e: Element?, name: String): String? = e?.let { child(it, name)?.textContent?.trim() }

    /** Depth-first search for all descendants with this local name. */
    fun descendants(e: Element, name: String): List<Element> {
        val out = mutableListOf<Element>()
        fun walk(x: Element) {
            for (c in children(x)) {
                if (localName(c).equals(name, ignoreCase = true)) out += c
                walk(c)
            }
        }
        walk(e)
        return out
    }

    fun escape(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}
