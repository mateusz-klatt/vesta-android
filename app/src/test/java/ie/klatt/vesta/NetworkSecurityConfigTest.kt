package ie.klatt.vesta

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class NetworkSecurityConfigTest {
    @Test
    fun releaseConfigTrustsOnlySystemCasWithoutCleartext() {
        val root = parse("src/main/res/xml/network_security_config.xml")
        assertEquals(listOf("system"), baseConfigAnchors(root))
        assertTrue(certificateSources(root).all { it.second == "system" })
        assertEquals(0, root.getElementsByTagName("debug-overrides").length)
        assertTrue(cleartextValues(root).all { it == "false" })
        // Android 17 permits loopback http by default, so release must deny it explicitly.
        assertEquals(LOOPBACK, loopbackDomains(root, cleartext = "false"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))
    }

    @Test
    fun debugConfigTrustsUserCasOnlyThroughDebugOverrides() {
        val root = parse("src/debug/res/xml/network_security_config.xml")
        assertEquals(listOf("system"), baseConfigAnchors(root))
        val sources = certificateSources(root)
        assertEquals(setOf("system"), sources.filterNot { it.first }.map { it.second }.toSet())
        assertEquals(listOf("user", "system"), sources.filter { it.first }.map { it.second })
        assertEquals(1, root.getElementsByTagName("debug-overrides").length)
    }

    @Test
    fun debugConfigPermitsCleartextOnlyForLoopback() {
        val root = parse("src/debug/res/xml/network_security_config.xml")
        assertEquals("false", (root.getElementsByTagName("base-config").item(0) as Element).getAttribute("cleartextTrafficPermitted"))
        assertEquals(LOOPBACK, loopbackDomains(root, cleartext = "true"))
    }

    /** Domains of the single `<domain-config>` with the given cleartext setting; subdomains must be off. */
    private fun loopbackDomains(root: Element, cleartext: String): List<String> {
        val configs = root.getElementsByTagName("domain-config").elements()
            .filter { it.getAttribute("cleartextTrafficPermitted") == cleartext }
        assertEquals(1, configs.size)
        val domains = configs.single().getElementsByTagName("domain").elements()
        domains.forEach { assertEquals("false", it.getAttribute("includeSubdomains")) }
        return domains.map { it.textContent.trim() }
    }

    private companion object {
        val LOOPBACK = listOf("localhost", "127.0.0.1", "::1")
    }

    private fun parse(path: String): Element =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(path)).documentElement

    private fun baseConfigAnchors(root: Element): List<String> {
        val baseConfigs = root.getElementsByTagName("base-config").elements()
        assertEquals(1, baseConfigs.size)
        return baseConfigs.single().getElementsByTagName("certificates").elements().map { it.getAttribute("src") }
    }

    /** Every `<certificates>` source, paired with whether it sits inside `<debug-overrides>`. */
    private fun certificateSources(root: Element): List<Pair<Boolean, String>> =
        root.getElementsByTagName("certificates").elements().map { it.insideDebugOverrides() to it.getAttribute("src") }

    private fun cleartextValues(root: Element): List<String> =
        root.getElementsByTagName("*").elements()
            .filter { it.hasAttribute("cleartextTrafficPermitted") }
            .map { it.getAttribute("cleartextTrafficPermitted") }

    private fun Element.insideDebugOverrides(): Boolean =
        generateSequence(parentNode) { it.parentNode }.any { it is Element && it.tagName == "debug-overrides" }

    private fun org.w3c.dom.NodeList.elements(): List<Element> = (0 until length).map { item(it) as Element }
}
