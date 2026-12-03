package dev.noema.office

import dev.noema.office.stax.XMLEventFactory
import dev.noema.office.stax.XMLInputFactory
import dev.noema.office.stax.XMLOutputFactory
import dev.noema.office.stax.XMLStreamConstants
import dev.noema.office.stax.XMLStreamException
import java.net.URI
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

internal object OfficeArchive {
    private const val factoryPrefix = "dev.noema.office.stax."
    private val inputFactory by lazy {
        System.setProperty(factoryPrefix + "XMLInputFactory", "com.fasterxml.aalto.stax.InputFactoryImpl")
        System.setProperty(factoryPrefix + "XMLOutputFactory", "com.fasterxml.aalto.stax.OutputFactoryImpl")
        System.setProperty(factoryPrefix + "XMLEventFactory", "com.fasterxml.aalto.stax.EventFactoryImpl")
        check(XMLOutputFactory.newInstance().javaClass.name == "com.fasterxml.aalto.stax.OutputFactoryImpl")
        check(XMLEventFactory.newInstance().javaClass.name == "com.fasterxml.aalto.stax.EventFactoryImpl")
        XMLInputFactory.newInstance().apply {
            check(javaClass.name == "com.fasterxml.aalto.stax.InputFactoryImpl")
            setProperty(XMLInputFactory.SUPPORT_DTD, false)
            setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
            setXMLResolver { _, _, _, _ -> throw XMLStreamException("External entities are disabled") }
        }
    }

    fun initialize() {
        check(inputFactory.getProperty(XMLInputFactory.SUPPORT_DTD) == false)
        check(inputFactory.getProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES) == false)
    }

    /** Bound both the compressed input and actual expanded bytes before POI reads it. */
    fun verify(bytes: ByteArray) {
        initialize()
        require(bytes.size in 1..8 * 1024 * 1024)
        val buffer = ByteArray(8192)
        var expanded = 0
        val paths = mutableSetOf<String>()
        ZipInputStream(bytes.inputStream()).use { archive ->
            while (true) {
                val entry = archive.nextEntry ?: break
                val path = entry.name
                require(path.length <= 256 && !path.startsWith('/') && '\\' !in path && ':' !in path &&
                    path.split('/').none { it == "." || it == ".." } && path.none(Char::isISOControl))
                require(paths.add(path) && paths.size <= 256) { "Duplicate or oversized Office archive" }
                val xml = if (path.endsWith(".xml", true) || path.endsWith(".rels", true)) ByteArrayOutputStream() else null
                var local = 0
                while (true) {
                    val length = archive.read(buffer)
                    if (length < 0) break
                    local += length
                    expanded += length
                    require(local <= 4 * 1024 * 1024 && expanded <= 16 * 1024 * 1024) { "Office archive expansion exceeds the limit" }
                    xml?.write(buffer, 0, length)
                }
                if (xml != null) verifyXml(xml.toByteArray(), path.endsWith(".rels", true))
                archive.closeEntry()
            }
        }
        require("[Content_Types].xml" in paths && "_rels/.rels" in paths) { "Office package is incomplete" }
    }

    private fun verifyXml(bytes: ByteArray, relationships: Boolean) {
        try {
            val stream = inputFactory.createXMLStreamReader(bytes.inputStream())
            try {
                while (stream.hasNext()) when (stream.next()) {
                    XMLStreamConstants.DTD, XMLStreamConstants.ENTITY_REFERENCE -> throw IllegalArgumentException("Office XML contains a DTD or external entity")
                    XMLStreamConstants.START_ELEMENT -> if (relationships && stream.localName == "Relationship") {
                        val mode = stream.getAttributeValue(null, "TargetMode")
                        val target = stream.getAttributeValue(null, "Target")
                        val type = stream.getAttributeValue(null, "Type")
                        require(if (mode.equals("External", true)) passiveHyperlink(type, target)
                            else target != null && ':' !in target && !target.startsWith("//")) {
                            "External Office relationships are unsupported"
                        }
                    }
                }
            } finally {
                stream.close()
            }
        } catch (failure: XMLStreamException) {
            throw IllegalArgumentException("Office XML could not be validated", failure)
        }
    }
}


/** Hyperlink targets are retained as document metadata. Verification never resolves them. */
internal fun passiveHyperlink(type: String?, target: String?): Boolean {
    if (type != "$REL/hyperlink" || target == null || target.length > 4096) return false
    val uri = runCatching { URI(target) }.getOrNull() ?: return false
    return uri.scheme?.lowercase(java.util.Locale.ROOT) in setOf("https", "http") &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null
}
