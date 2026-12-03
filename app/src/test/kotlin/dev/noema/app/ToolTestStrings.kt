package dev.noema.app

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Exercise the resources used by the Android host with a fixed locale in JVM tests. */
internal fun toolTestStrings(
    folder: String = "values-zh-rCN",
    resourceRoot: String = ".",
    idsClass: Class<*> = R.string::class.java,
): ToolStrings {
    val values = mutableMapOf<String, String>()
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    for (source in listOf("main", "full")) {
        File(resourceRoot, "src/$source/res/$folder").listFiles().orEmpty().filter { it.extension == "xml" }.forEach { file ->
            val nodes = factory.newDocumentBuilder().parse(file).getElementsByTagName("string")
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                values[node.attributes.getNamedItem("name").nodeValue] = node.textContent.replace("\\n", "\n")
            }
        }
    }
    val ids = idsClass.fields.associate { it.getInt(null) to it.name }
    return ToolStrings { id, args -> String.format(Locale.ROOT, values.getValue(ids.getValue(id)), *args) }
}
