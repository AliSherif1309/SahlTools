package com.sahl.tools

import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class ArabicStringsQualityTest {
    private val badWords = Regex(
        """(?<![\p{L}\p{M}])(?:[وفبك]?(?:ال|لل|ل)?)(اعدادات|اشعارات|اضافة|الغاء|اغلاق|انشاء|ايقاف|اظهار|اخفاء|اعادة|ارسال|اذن|امس|او|اكثر|اقل|افضل|اسبوع|قائمه|نسخه|مهمه|عاده|شاشه|لغه|نافذه|الي|علي|حتي|اخري|متي|اضافه|إضافه|المشاركه|اعاده|إعاده|أخري|الإعدادت|داكنه)(?![\p{L}\p{M}])"""
    )
    private val arabic = Regex("""[\p{IsArabic}&&\p{L}]""")
    private val comma = Regex("""[\p{IsArabic}&&\p{L}][\p{M}]*\s*,\s*[\p{IsArabic}&&\p{L}]""")
    private val technical = Regex("""https?://[^\s]+|[A-Za-z0-9_./-]+(?:[?;][A-Za-z0-9_./=&%-]+)+""")
    private val format = Regex("""%(?:(\d+)\$)?([-#+0,(<]*)(\d+)?(?:\.\d+)?([tT])?([a-zA-Z%])""")
    private val quantities = setOf("zero", "one", "two", "few", "many", "other")

    private data class Resource(val kind: String, val values: Map<String, String>, val formatted: Boolean)

    private fun read(file: File): Map<String, Resource> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        val root = factory.newDocumentBuilder().parse(file).documentElement
        val result = linkedMapOf<String, Resource>()
        for (i in 0 until root.childNodes.length) {
            val element = root.childNodes.item(i) as? Element ?: continue
            if (element.tagName !in setOf("string", "plurals", "string-array")) continue
            if (element.getAttribute("translatable") == "false") continue
            val values = linkedMapOf<String, String>()
            if (element.tagName == "string") {
                values[""] = element.textContent
            } else {
                for (j in 0 until element.childNodes.length) {
                    val item = element.childNodes.item(j) as? Element ?: continue
                    if (item.tagName != "item") continue
                    val key = if (element.tagName == "plurals") item.getAttribute("quantity") else values.size.toString()
                    check(values.put(key, item.textContent) == null) { "Duplicate item in $file: $key" }
                }
            }
            val name = element.getAttribute("name")
            check(result.put(name, Resource(element.tagName, values, element.getAttribute("formatted") != "false")) == null) {
                "Duplicate resource in $file: $name"
            }
        }
        return result
    }

    private fun placeholders(value: String): Pair<List<String>, Boolean> {
        var implicit = 0
        var previous = 0
        val args = mutableListOf<String>()
        var malformed = false
        for (match in format.findAll(value)) {
            val (index, flags, _, date, conversion) = match.destructured
            if (conversion == "%" || (conversion == "n" && date.isEmpty())) {
                args.add("literal:$conversion")
                continue
            }
            if (conversion !in "bBhHsScCdoxXeEfgGaA" && date.isEmpty()) malformed = true
            val position = when {
                '<' in flags -> previous
                index.isNotEmpty() -> index.toIntOrNull() ?: 0
                else -> ++implicit
            }
            if (position <= 0) malformed = true
            previous = position
            args.add("$position:$date$conversion")
        }
        if (Regex("""%(?:\d+\$[\w]*|\d+\$?|[A-Za-z])""").containsMatchIn(format.replace(value, ""))) malformed = true
        return args.sorted() to malformed
    }

    private fun proseErrors(value: String): List<String> {
        val clean = technical.replace(format.replace(value, ""), "")
        val errors = mutableListOf<String>()
        badWords.findAll(clean).forEach { errors.add("incorrect spelling: " + it.value) }
        if (arabic.containsMatchIn(clean) && ('?' in clean || ';' in clean)) errors.add("ASCII question mark or semicolon")
        if (comma.containsMatchIn(clean)) errors.add("ASCII comma between Arabic words")
        if (Regex(" {2,}").containsMatchIn(value)) errors.add("double spaces")
        return errors
    }

    @Test
    fun arabicResourcesMeetStandard() {
        val resDir = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .flatMap { sequenceOf(File(it, "src/main/res"), File(it, "app/src/main/res")) }
            .firstOrNull { File(it, "values/strings.xml").isFile }
            ?: error("Cannot locate app/src/main/res")
        val en = read(File(resDir, "values/strings.xml"))
        val ar = read(File(resDir, "values-ar/strings.xml"))
        val errors = mutableListOf<String>()
        (en.keys - ar.keys).forEach { errors.add("$it missing Arabic resource") }
        (ar.keys - en.keys).forEach { errors.add("$it missing English resource") }
        for ((key, localized) in ar) {
            val source = en[key] ?: continue
            if (source.kind != localized.kind || source.formatted != localized.formatted) {
                errors.add("$key resource type or formatted attribute mismatch")
                continue
            }
            if (source.kind == "plurals") {
                if (localized.values.keys != quantities) errors.add("$key requires all six Arabic plural quantities")
            } else if (source.values.keys != localized.values.keys) {
                errors.add("$key item parity mismatch")
            }
            for ((quantity, value) in localized.values) {
                val itemLabel = "$key[$quantity]"
                if (value.isBlank()) errors.add("$itemLabel empty Arabic translation")
                proseErrors(value).forEach { errors.add("$itemLabel $it") }
                if (!source.formatted) continue
                val expected = source.values[quantity] ?: source.values["other"] ?: continue
                val (enArgs, enBroken) = placeholders(expected)
                val (arArgs, arBroken) = placeholders(value)
                if (enBroken || arBroken || enArgs != arArgs) errors.add("$itemLabel placeholder mismatch: $enArgs vs $arArgs")
            }
        }
        assertTrue(errors.joinToString("\n"), errors.isEmpty())
    }

    @Test
    fun detectsRegressions() {
        for (bad in listOf("الاعدادات", "والاشعارات", "قائمه", "علي", "هل انتهيت?", "نعم; لا", "حفظ, إلغاء", "حفظ  الآن")) {
            assertTrue(bad, proseErrors(bad).isNotEmpty())
        }
        for (good in listOf("الإعدادات", "على الشاشة", "حفظ، إلغاء", "هل انتهيت؟", "الرابط https://example.org/?a=1;b=2", "فتح %1\$s")) {
            assertTrue(good, proseErrors(good).isEmpty())
        }
        assertTrue(placeholders("%2\$d %1\$s") == placeholders("%1\$s %2\$d"))
        assertTrue(placeholders("%1\$s").first != placeholders("%1\$d").first)
        assertTrue(placeholders("%1\$").second)
    }
}
