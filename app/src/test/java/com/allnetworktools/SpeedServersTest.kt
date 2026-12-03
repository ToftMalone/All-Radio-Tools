package com.allnetworktools

import com.allnetworktools.data.net.SpeedProvider
import com.allnetworktools.data.net.SpeedServer
import com.allnetworktools.data.net.SpeedServers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class SpeedServersTest {
    @Test fun ooklaList() {
        val l = SpeedServers.parseOokla(
            """[{"url":"http:\/\/perf.keyyo.net:8080\/speedtest\/upload.php","lat":"48.8742","lon":"2.3470","name":"Paris","country":"France","sponsor":"KEYYO","id":"27961","host":"perf.keyyo.net:8080"},
               {"name":"Bad","host":"evil host:80"},{"name":"No host"}]""",
        )
        assertEquals(1, l.size)
        val s = l[0]
        assertEquals("perf.keyyo.net", s.host); assertEquals(8080, s.port)
        assertEquals("KEYYO · Paris", s.label); assertEquals(48.8742, s.lat!!, 1e-6)
        assertTrue(s.path(true, 0, "1", null).startsWith("/hello?nocache="))
        assertTrue(s.path(true, 25_000_000, "1", null).matches(Regex("""/download\?nocache=\d+&size=25000000""")))
        assertTrue(s.path(false, 1000, "1", null).startsWith("/upload?nocache="))
        assertEquals(Long.MAX_VALUE, s.uploadChunk)
    }

    @Test fun libreSpeedList() {
        val l = SpeedServers.parseLibre(
            """[{"name":"Amsterdam, Netherlands (Clouvider)","server":"https:\/\/ams.speedtest.clouvider.net\/backend","dlURL":"garbage.php","ulURL":"empty.php","pingURL":"empty.php","sponsorName":"Clouvider"},
               {"name":"Root","server":"\/\/speed.example.org\/","dlURL":"backend\/garbage.php","ulURL":"backend\/empty.php","pingURL":"backend\/empty.php"},
               {"name":"Clear text","server":"http:\/\/plain.example.org\/","dlURL":"garbage.php","ulURL":"empty.php","pingURL":"empty.php"},
               {"name":"Elsewhere","server":"https:\/\/a.example.org\/","dlURL":"https:\/\/b.example.org\/garbage.php","ulURL":"empty.php","pingURL":"empty.php"}]""",
        )
        assertEquals(listOf("ams.speedtest.clouvider.net", "speed.example.org"), l.map { it.host })
        val a = l[0]
        assertEquals(SpeedProvider.LibreSpeed, a.provider)
        assertTrue(a.path(true, 0, "", null).startsWith("/backend/empty.php?r="))
        // Whole mebibytes, rounded up: 100 kB asks for 1 MiB, 25 MB for 24 MiB.
        assertTrue(a.path(true, 100_000, "", null).startsWith("/backend/garbage.php?ckSize=1&r="))
        assertTrue(a.path(true, 25_000_000, "", null).startsWith("/backend/garbage.php?ckSize=24&r="))
        assertTrue(a.path(false, 1000, "", null).startsWith("/backend/empty.php?r="))
        assertEquals("/backend/garbage.php", l[1].path(true, 1, "", null).substringBefore('?'))
        assertEquals(4_000_000L, a.uploadChunk)
    }

    @Test fun cloudflareUnchanged() {
        assertEquals("/__down?measId=7&during=idle&bytes=0", SpeedServer.Cloudflare.path(true, 0, "7", "idle"))
        assertEquals("/__up?measId=7&bytes=1000", SpeedServer.Cloudflare.path(false, 1000, "7", null))
        assertEquals(443, SpeedServer.Cloudflare.port)
    }
}
