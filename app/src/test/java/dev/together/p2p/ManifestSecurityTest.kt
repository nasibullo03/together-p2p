package dev.together.p2p

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ManifestSecurityTest {

    private fun findManifestFile(): File {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("AndroidManifest.xml not found in ${File(".").absolutePath}")
    }

    @Test
    fun manifestEnforcesPlayComplianceAndZeroForbiddenPermissions() {
        val manifestFile = findManifestFile()
        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifestFile)

        val ns = "http://schemas.android.com/apk/res/android"
        val app = doc.getElementsByTagName("application").item(0)
        assertTrue("Missing <application>", app != null)
        val allowBackup = app!!.attributes.getNamedItemNS(ns, "allowBackup")?.nodeValue
        val usesCleartext = app.attributes.getNamedItemNS(ns, "usesCleartextTraffic")?.nodeValue
        assertFalse("allowBackup must be false", allowBackup != "false")
        assertFalse("usesCleartextTraffic must be false", usesCleartext != "false")

        val perms = mutableSetOf<String>()
        val nodes = doc.getElementsByTagName("uses-permission")
        for (i in 0 until nodes.length) {
            val name = nodes.item(i).attributes.getNamedItemNS(ns, "name")?.nodeValue
            if (name != null) perms += name
        }

        val forbidden = listOf(
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.READ_MEDIA_IMAGES",
            "com.google.android.gms.permission.AD_ID",
            "android.permission.ACCESS_ADSERVICES_AD_ID",
            "android.permission.ACCESS_ADSERVICES_ATTRIBUTION",
            "android.permission.ACCESS_ADSERVICES_TOPICS",
        )
        for (f in forbidden) {
            assertFalse("Forbidden permission declared: $f", f in perms)
        }

        val required = listOf(
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_LOCATION",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
        )
        for (r in required) {
            assertTrue("Missing required permission: $r", r in perms)
        }
    }

    @Test
    fun googleMapsFlagDefaultsToDisabled() {
        assertFalse("ENABLE_GOOGLE_MAPS must default to false", BuildConfig.ENABLE_GOOGLE_MAPS)
    }

    @Test
    fun flavorManifestsAndFilePathsIsolateUpdaterFromPlayFlavor() {
        val mainPaths = listOf(
            File("src/main/res/xml/file_paths.xml"),
            File("app/src/main/res/xml/file_paths.xml"),
        ).first { it.exists() }.readText()
        assertFalse("main file_paths.xml (used by play) must NOT declare updates/ path", mainPaths.contains("updates/"))
        assertTrue("main file_paths.xml must keep diag_export/", mainPaths.contains("diag_export/"))

        val githubPaths = listOf(
            File("src/github/res/xml/file_paths.xml"),
            File("app/src/github/res/xml/file_paths.xml"),
        ).first { it.exists() }.readText()
        assertTrue("github file_paths.xml must declare updates/", githubPaths.contains("updates/"))

        val githubManifest = listOf(
            File("src/github/AndroidManifest.xml"),
            File("app/src/github/AndroidManifest.xml"),
        ).first { it.exists() }.readText()
        assertTrue(githubManifest.contains("android.permission.REQUEST_INSTALL_PACKAGES"))
    }
}
