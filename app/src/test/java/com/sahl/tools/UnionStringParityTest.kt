package com.sahl.tools

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class UnionStringParityTest {
    private fun strings(file: File): Map<String, List<String>> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
        val result = mutableMapOf<String, List<String>>()
        val placeholders = Regex("%(?:[0-9]+\\$)?[sdif]")
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            val key = node.attributes.getNamedItem("name").nodeValue
            check(key !in result) { "Duplicate string: $key" }
            result[key] = placeholders.findAll(node.textContent).map { it.value }.sorted().toList()
        }
        return result
    }

    @Test fun englishAndArabicKeysAndPlaceholdersMatch() {
        val root = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
        assertEquals(strings(File(root, "values/strings.xml")), strings(File(root, "values-ar/strings.xml")))
    }
}
