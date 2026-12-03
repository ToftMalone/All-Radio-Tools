package com.allnetworktools

import com.allnetworktools.data.net.SpeedServers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class SpeedServersTest {
    @Test fun nearestServers() {
        val l = SpeedServers.parse(
            """[{"url":"http:\/\/perf.keyyo.net:8080\/speedtest\/upload.php","lat":"48.8742","lon":"2.3470","name":"Paris","country":"France","sponsor":"KEYYO","id":"27961","host":"perf.keyyo.net:8080"},
               {"name":"Bad","host":"evil host:80"},{"name":"No host"}]""",
        )
        assertEquals(1, l.size)
        val s = l[0]
        assertEquals("perf.keyyo.net", s.host); assertEquals(8080, s.port)
        assertEquals("KEYYO · Paris", s.label); assertEquals(48.8742, s.lat!!, 1e-6)
        assertTrue(s.path(true, 0, "1").startsWith("/hello?nocache="))
        assertTrue(s.path(true, 25_000_000, "1").matches(Regex("""/download\?nocache=\d+&size=25000000""")))
        assertTrue(s.path(false, 1000, "1").startsWith("/upload?nocache="))
    }

    @Test fun clientDetails() {
        val c = SpeedServers.parseClient(
            """<?xml version="1.0" encoding="UTF-8"?>
<settings>
<client ip="203.0.113.42" lat="45.76" lon="4.84" isp="Free SAS &amp; Co" isprating="3.7" rating="0" country="FR" />
<server-config threadcount="4" />
</settings>""",
        )!!
        assertEquals("203.0.113.42", c.ip)
        assertEquals("Free SAS & Co", c.isp)
        assertEquals("FR", c.country)
        assertEquals(45.76, c.lat!!, 1e-9)
        assertNull(SpeedServers.parseClient("<settings/>"))
    }
}
