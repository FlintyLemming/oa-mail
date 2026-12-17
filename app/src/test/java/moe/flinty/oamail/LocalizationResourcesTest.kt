package moe.flinty.oamail

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import moe.flinty.oamail.ui.AppLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class LocalizationResourcesTest {
    @Test
    fun englishDefaultAndChineseStringsHaveExactKeyAndPlaceholderParity() {
        val enFile = locateResourceFile("src/main/res/values/strings.xml")
        val zhFile = locateResourceFile("src/main/res/values-zh/strings.xml")

        val en = parseStringsXml(enFile)
        val zh = parseStringsXml(zhFile)

        val missingInZh = en.strings.keys - zh.strings.keys
        val missingInEn = zh.strings.keys - en.strings.keys
        assertTrue("Keys missing in values-zh/strings.xml: $missingInZh", missingInZh.isEmpty())
        assertTrue("Keys missing in values/strings.xml: $missingInEn", missingInEn.isEmpty())
        assertEquals(en.plurals.keys, zh.plurals.keys)

        // Release app name must never carry debug preview branding.
        assertEquals("OA Mail", en.strings["app_name"])
        assertEquals("OA Mail", zh.strings["app_name"])

        // Default locale strings must be English with zero CJK characters and non-blank values.
        val cjkRegex = Regex("[\u4E00-\u9FFF]")
        for ((key, value) in en.strings) {
            assertTrue("English string '$key' must not be blank", value.isNotBlank())
            assertFalse(
                "English default string '$key' contains unexpected CJK text: $value",
                cjkRegex.containsMatchIn(value),
            )
            assertFalse(
                "Release string '$key' must not contain debug branding: $value",
                value.contains("OA Mail Preview", ignoreCase = true),
            )
        }

        // Chinese locale strings must be non-blank and localized.
        for ((key, value) in zh.strings) {
            assertTrue("Chinese string '$key' must not be blank", value.isNotBlank())
        }
        assertTrue(
            "Expected Chinese translation for nav_mail",
            cjkRegex.containsMatchIn(zh.strings.getValue("nav_mail")),
        )

        // Verify format placeholders match between EN and ZH for all formatted strings.
        val placeholderRegex = Regex("""%\d+\$(?:\.\d+)?[sd]""")
        for (key in en.strings.keys) {
            val enPlaceholders = placeholderRegex.findAll(en.strings.getValue(key)).map { it.value }.toList().sorted()
            val zhPlaceholders = placeholderRegex.findAll(zh.strings.getValue(key)).map { it.value }.toList().sorted()
            assertEquals("Format placeholders mismatch for key '$key'", enPlaceholders, zhPlaceholders)
        }

        // English plurals must provide both one & other forms.
        val enImagePlurals = en.plurals.getValue("images_allowed_count")
        assertTrue("English plural images_allowed_count must include quantity='one'", "one" in enImagePlurals)
        assertTrue("English plural images_allowed_count must include quantity='other'", "other" in enImagePlurals)
    }

    @Test
    fun privacyPolicyUrlUsesCanonicalPublicHttpsEndpoint() {
        assertEquals(
            "https://flintylemming.github.io/oa-mail/privacy-policy.html",
            AppLinks.PRIVACY_POLICY_URL,
        )
        assertTrue(AppLinks.PRIVACY_POLICY_URL.startsWith("https://"))
    }

    private data class ParsedResources(
        val strings: Map<String, String>,
        val plurals: Map<String, Map<String, String>>,
    )

    private fun parseStringsXml(file: File): ParsedResources {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        doc.documentElement.normalize()

        val strings = LinkedHashMap<String, String>()
        val stringNodes = doc.getElementsByTagName("string")
        for (i in 0 until stringNodes.length) {
            val element = stringNodes.item(i) as Element
            val name = element.getAttribute("name")
            assertFalse("Duplicate <string name=\"$name\"> in ${file.path}", name in strings)
            strings[name] = element.textContent
        }

        val plurals = LinkedHashMap<String, Map<String, String>>()
        val pluralNodes = doc.getElementsByTagName("plurals")
        for (i in 0 until pluralNodes.length) {
            val element = pluralNodes.item(i) as Element
            val name = element.getAttribute("name")
            val items = LinkedHashMap<String, String>()
            val itemNodes = element.getElementsByTagName("item")
            for (j in 0 until itemNodes.length) {
                val item = itemNodes.item(j) as Element
                items[item.getAttribute("quantity")] = item.textContent
            }
            plurals[name] = items
        }

        return ParsedResources(strings = strings, plurals = plurals)
    }

    private fun locateResourceFile(relativeFromApp: String): File {
        val workingDir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val candidates = listOf(
            File(workingDir, relativeFromApp),
            File(workingDir, "app/$relativeFromApp"),
        ).map(File::normalize)
        return candidates.firstOrNull(File::isFile)
            ?: error("Unable to locate $relativeFromApp from '${workingDir.path}'")
    }
}
