package com.allnetworktools

import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

/** Nothing of the app's data (sightings with their position, debug journal, settings) leaves the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BackupRulesTest {
    private val domains = setOf("root", "file", "database", "sharedpref", "external")

    @Test fun cloudBackupAndDeviceTransferExcludeEveryDomain() {
        val app = ApplicationProvider.getApplicationContext<android.app.Application>()
        val excluded = HashMap<String, MutableSet<String>>()
        var section: String? = null
        app.resources.getXml(R.xml.data_extraction_rules).use { x ->
            while (x.next() != XmlPullParser.END_DOCUMENT) {
                if (x.eventType == XmlPullParser.START_TAG) when (x.name) {
                    "cloud-backup", "device-transfer" -> section = x.name
                    "include" -> throw AssertionError("nothing is included")
                    "exclude" -> {
                        assertEquals(".", x.getAttributeValue(null, "path"))
                        excluded.getOrPut(section!!) { HashSet() } += x.getAttributeValue(null, "domain")
                    }
                }
            }
        }
        assertEquals(mapOf("cloud-backup" to domains, "device-transfer" to domains), excluded)
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    @Test fun manifestPointsToTheRules() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).first { it.exists() }.readText()
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
        assertTrue(manifest.contains("android:fullBackupContent=\"false\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
    }
}
