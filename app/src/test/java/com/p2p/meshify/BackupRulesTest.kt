package com.p2p.meshify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Guards the backup exclusions and the device-identity error hint.
 *
 * The Tink device keysets are encrypted with non-exportable Android Keystore
 * master keys, so a restored keyset file without its master key makes the
 * device identity unloadable. The pref files named by
 * AndroidKeystoreKeysetProvider.KEYSET_PREF_KEY and SIGNING_KEYSET_PREF_KEY
 * must stay excluded from cloud backup and device transfer.
 */
class BackupRulesTest {

    @Test
    fun `backup rules exclude the device keyset files`() {
        val document = parseXml(locate("src/main/res/xml/backup_rules.xml", "app/src/main/res/xml/backup_rules.xml"))
        val excluded = excludedSharedPrefPaths(document.documentElement)

        for (keysetFile in KEYSET_PREF_FILES) {
            assertTrue("backup_rules.xml must exclude $keysetFile", keysetFile in excluded)
        }
    }

    @Test
    fun `data extraction rules exclude the device keyset files in cloud backup and device transfer`() {
        val document = parseXml(locate("src/main/res/xml/data_extraction_rules.xml", "app/src/main/res/xml/data_extraction_rules.xml"))

        for (sectionName in listOf("cloud-backup", "device-transfer")) {
            val section = document.getElementsByTagName(sectionName).item(0) as? Element
                ?: error("data_extraction_rules.xml is missing the $sectionName section")
            val excluded = excludedSharedPrefPaths(section)

            for (keysetFile in KEYSET_PREF_FILES) {
                assertTrue("$sectionName must exclude $keysetFile", keysetFile in excluded)
            }
        }
    }

    @Test
    fun `device identity hint does not tell the user to restart the app`() {
        val englishHint = stringValue(
            locate("core/common/src/main/res/values/strings.xml"),
            HINT_KEY,
        )
        assertFalse(englishHint.contains("Restart the app"))
        assertTrue(englishHint.contains("erases your chats"))
        assertTrue(englishHint.contains("uninstall and reinstall"))

        val arabicHint = stringValue(
            locate("core/common/src/main/res/values-ar/strings.xml"),
            HINT_KEY,
        )
        assertFalse(arabicHint.contains("أعد تشغيل التطبيق"))
        assertTrue(arabicHint.contains("يمحو محادثاتك"))
        assertTrue(arabicHint.contains("أزل التطبيق ثم أعد تثبيته"))
    }

    private fun excludedSharedPrefPaths(section: Element): Set<String> {
        val paths = mutableSetOf<String>()
        val children = section.childNodes
        for (index in 0 until children.length) {
            val child = children.item(index) as? Element ?: continue
            if (child.tagName == "exclude" && child.getAttribute("domain") == "sharedpref") {
                paths.add(child.getAttribute("path"))
            }
        }
        return paths
    }

    private fun stringValue(file: File, key: String): String {
        val strings = parseXml(file).getElementsByTagName("string")
        for (index in 0 until strings.length) {
            val element = strings.item(index) as Element
            if (element.getAttribute("name") == key) {
                return element.textContent.orEmpty()
            }
        }
        error("Missing string $key in $file")
    }

    private fun parseXml(file: File): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.isXIncludeAware = false
        factory.isExpandEntityReferences = false
        return factory.newDocumentBuilder().parse(file)
    }

    private fun locate(vararg relativePaths: String): File {
        var directory: File? = File(System.getProperty("user.dir").orEmpty())
        while (directory != null) {
            for (relativePath in relativePaths) {
                val candidate = File(directory, relativePath)
                if (candidate.isFile) {
                    return candidate
                }
            }
            directory = directory.parentFile
        }
        error("Could not locate ${relativePaths.joinToString()} from ${System.getProperty("user.dir")}")
    }

    private companion object {
        const val HINT_KEY = "error_device_identity_unavailable_hint"

        // AndroidKeystoreKeysetProvider passes KEYSET_PREF_KEY /
        // SIGNING_KEYSET_PREF_KEY as the prefFileName to withSharedPref.
        val KEYSET_PREF_FILES = listOf(
            "device_keyset.xml",
            "device_signing_keyset.xml",
        )
    }
}
