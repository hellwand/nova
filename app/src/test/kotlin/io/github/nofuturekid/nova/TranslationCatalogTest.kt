package io.github.nofuturekid.nova

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Check the source files, so resource fallback cannot hide an incomplete translation. */
class TranslationCatalogTest {
    private val res = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    private val parameter = Regex("""%([0-9]+)[$](?:[.][0-9]+)?([a-zA-Z])""")

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }

    private fun catalog(folder: String): Map<String, Element> {
        val entries = res.resolve(folder).listFiles().orEmpty()
            .filter { it.extension == "xml" && (it.name == "strings.xml" || it.name == "widget.xml" || it.name.startsWith("extensions")) }
            .flatMap { parser.parse(it).documentElement.children() }
            .filterNot { it.getAttribute("translatable") == "false" }
        val index = entries.associateBy { it.tagName + "/" + it.getAttribute("name") }
        assertEquals("Duplicate keys in $folder", entries.size, index.size)
        return index
    }

    private fun placeholders(item: Element) = parameter.findAll(item.textContent)
        .map { it.groupValues[1] + it.groupValues[2] }.sorted().toList()

    @Test fun allAdvertisedLanguagesHaveCompleteResources() {
        val languages = parser.parse(res.resolve("xml/locales_config.xml")).documentElement.children()
            .map { it.getAttribute("android:name") }
        assertTrue(languages.containsAll(listOf("en", "de", "ru")))
        val english = catalog("values")
        for (locale in languages.filterNot { it == "en" }) {
            val folder = if ('-' in locale) "values-b+" + locale.replace('-', '+') else "values-$locale"
            val translated = catalog(folder)
            assertEquals(locale, english.keys, translated.keys)
            for ((key, source) in english) {
                val target = translated.getValue(key)
                val plural = target.tagName == "plurals"
                val items = if (plural) target.children() else listOf(target)
                if (plural) {
                    val forms = items.map { it.getAttribute("quantity") }
                    val required = when (locale) {
                        "ru" -> listOf("one", "few", "many", "other")
                        "de" -> listOf("one", "other")
                        else -> listOf("other")
                    }
                    assertTrue("$locale $key missing plural forms", forms.containsAll(required))
                }
                val expected = if (plural) source.children().single { it.getAttribute("quantity") == "other" } else source
                for (item in items) {
                    assertTrue("$locale $key is empty", item.textContent.isNotBlank())
                    assertEquals("$locale $key", placeholders(expected), placeholders(item))
                }
            }
        }
    }
}
