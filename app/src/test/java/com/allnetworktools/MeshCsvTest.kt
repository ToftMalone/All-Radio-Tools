package com.allnetworktools

import com.allnetworktools.data.sdr.MeshPacketRow
import com.allnetworktools.data.sdr.MeshSnapshot
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class MeshCsvTest {
    /** Node names and packet details come from strangers over the air: a ';' or a tab in them is quoted like a ','. */
    @Test fun semicolonTabAndCrAreQuoted() {
        val c = com.allnetworktools.ui.pages.sdr.MeshtasticController(com.allnetworktools.data.sdr.SdrRepository(org.robolectric.RuntimeEnvironment.getApplication()), kotlinx.coroutines.MainScope())
        val p = MeshPacketRow(0L, "x;=cmd|'/c calc'!A1", "a\tb", "TEXT", "c\rd", false, 869_525_000L, 11, 250_000.0, 5.0, 1, 20)
        c.setForTest(MeshSnapshot(emptyList(), emptyList(), listOf(p), 1, 1, 0))
        val row = c.csv()
        assertTrue(row, row.contains(",\"x;=cmd|'/c calc'!A1\",\"a\tb\",TEXT,\"c\rd\","))
    }
}
