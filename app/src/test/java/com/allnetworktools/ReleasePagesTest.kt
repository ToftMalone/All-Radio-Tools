package com.allnetworktools

import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.update.AppUpdater
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The changelog lists every version, however many pages GitHub cuts them into. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr")
class ReleasePagesTest {
    private val updater = AppUpdater(ApplicationProvider.getApplicationContext(), "0.1")
    private val asked = ArrayList<Int>()

    /** Versions 1.[from] down to 1.[to], as GitHub lists them. */
    private fun page(from: Int, to: Int) =
        (from downTo to).joinToString(",", "[", "]") { """{"tag_name":"v1.$it","draft":false,"prerelease":false,"body":"- $it"}""" }

    @Test fun aPageNotFullIsTheLast() {
        assertEquals(57, updater.releasesOf { asked += it; page(56, 0) }.size)
        assertEquals(listOf(1), asked)
    }

    @Test fun aFullPageIsFollowedByTheNext() {
        // One release came out between the two requests: v1.20 is on both pages.
        val list = updater.releasesOf { asked += it; if (it == 1) page(119, 20) else page(20, 0) }
        assertEquals(listOf(1, 2), asked)
        assertEquals((119 downTo 0).map { "v1.$it" }, list.map { it.tag })
    }

    @Test fun exactlyOneFullPage() {
        assertEquals(100, updater.releasesOf { asked += it; if (it == 1) page(99, 0) else "[]" }.size)
        assertEquals(listOf(1, 2), asked)
    }

    @Test fun itStopsWhateverGitHubAnswers() {
        updater.releasesOf { asked += it; page(99, 0) }
        assertEquals((1..10).toList(), asked)
    }

    @Test fun withoutANetworkTheErrorReachesThePage() {
        assertThrows(IOException::class.java) { updater.releasesOf { throw IOException("offline") } }
    }
}
