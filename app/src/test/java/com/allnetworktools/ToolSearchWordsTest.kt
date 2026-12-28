package com.allnetworktools

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.core.app.ApplicationProvider
import com.allnetworktools.data.net.Ionosonde
import com.allnetworktools.data.net.PropagationReport
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrKind
import com.allnetworktools.model.Network
import com.allnetworktools.model.Tool
import com.allnetworktools.ui.home.ToolSearchContent
import com.allnetworktools.ui.onboarding.permissionsSummary
import com.allnetworktools.ui.pages.TOOL_KEYWORDS
import com.allnetworktools.ui.pages.ToolHit
import com.allnetworktools.ui.pages.allToolHits
import com.allnetworktools.ui.pages.sdr.sdrCompatible
import com.allnetworktools.ui.pages.searchExamples
import com.allnetworktools.ui.pages.searchTools
import com.allnetworktools.util.S
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/** The tool search with everyday words, protocols and frequencies, and what opens or says it is ready without a radio. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w412dp-h915dp-xxhdpi", application = FakeApp::class)
class ToolSearchWordsTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    @After
    fun reset() {
        Scenario.sdrDevice.value = SdrDevice("HackRF One", null)
    }

    private fun tick(n: Int = 10) = repeat(n) {
        compose.mainClock.advanceTimeBy(100)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    private fun check(expected: Map<String, Tool>) {
        val all = allToolHits()
        expected.forEach { (word, tool) ->
            val found = searchTools(all, word).map { it.tool }
            assertTrue("\"$word\" should find $tool, found $found", tool in found)
        }
    }

    @Test fun frenchEverydayWords() {
        check(
            mapOf(
                "voiture" to Tool.Tpms, "voitures" to Tool.Tpms, "température" to Tool.Ism, "TEMPERATURE" to Tool.Ism,
                "orage" to Tool.Sferics, "foudre" to Tool.Sferics, "sonnette" to Tool.ProtoView, "train" to Tool.Gsmr,
                "bateau" to Tool.Ais, "bateaux" to Tool.Ais, "avion" to Tool.Adsb,
            ),
        )
        val all = allToolHits()
        listOf("voiture" to Tool.Tpms, "température" to Tool.Ism, "train" to Tool.Gsmr, "bateau" to Tool.Ais, "sonnette" to Tool.ProtoView).forEach { (word, tool) ->
            assertEquals("the most telling tool first for $word", tool, searchTools(all, word).first().tool)
        }
    }

    @Test @Config(qualifiers = "en") fun englishEverydayWords() = check(
        mapOf(
            "car" to Tool.Tpms, "plane" to Tool.Adsb, "planes" to Tool.Adsb, "boat" to Tool.Ais, "storm" to Tool.Sferics,
            "doorbell" to Tool.ProtoView, "tracker" to Tool.UnknownTrackers, "camera" to Tool.HiddenCam,
        ),
    )

    @Test fun protocolsAndFrequencies() = check(
        mapOf(
            "P25" to Tool.Listen, "D-STAR" to Tool.Listen, "dstar" to Tool.Listen, "M17" to Tool.Listen, "DMR" to Tool.Listen,
            "NXDN" to Tool.Listen, "YSF" to Tool.Listen, "1090" to Tool.Adsb, "433" to Tool.Ism, "433.92" to Tool.Tpms,
            "868" to Tool.Zwave, "446" to Tool.Pmr,
        ),
    )

    @Test fun nameThenFirstKeywordThenDescriptionThenOtherKeywords() {
        fun hit(tool: Tool, title: String, subtitle: String, vararg keywords: String) = ToolHit(Network.Sdr, tool, title, subtitle, "", keywords.toList())
        val all = listOf(
            hit(Tool.Ais, "A", "x", "boat", "storm"), hit(Tool.Dsc, "B", "x", "storm"),
            hit(Tool.Wefax, "C", "storm charts"), hit(Tool.Sferics, "Storm", "x"),
        )
        assertEquals(listOf(Tool.Sferics, Tool.Dsc, Tool.Wefax, Tool.Ais), searchTools(all, "storm").map { it.tool })
        assertEquals("every word is needed", listOf(Tool.Ais), searchTools(all, "boat storm").map { it.tool })
        assertTrue(searchTools(all, "torm").isEmpty())
    }

    @Test fun otherScripts() {
        fun found(keyword: String, query: String) = searchTools(listOf(ToolHit(Network.Sdr, Tool.Tpms, "TPMS", "", "", listOf(keyword))), query).isNotEmpty()
        assertTrue("inside a Japanese word", found("気温計", "温"))
        assertTrue("inside a Chinese word", found("暴风雨", "风雨"))
        assertTrue("inside a Thai word", found("สถานีรถไฟ", "รถไฟ"))
        assertTrue("Korean, by its beginning", found("초인종", "초인"))
        assertTrue("Vietnamese without its accents", found("đèn đường", "den duong"))
        assertTrue("Polish without its stroke", found("łódź", "lodz"))
        assertTrue("Turkish", found("ışık", "ISIK"))
        assertFalse("a Hindi vowel is part of the word", found("करें", "कार"))
    }

    @Test fun everyKeywordInEveryLanguage() {
        val names = TOOL_KEYWORDS.values.map { app.resources.getResourceEntryName(it) }.toSet() + "search_examples"
        val res = File(System.getProperty("ant.strings")!!).parentFile!!
        val files = res.listFiles { f -> f.name == "values" || f.name.startsWith("values-") }!!.map { File(it, "strings.xml") }.filter { it.exists() }
        assertEquals("languages", 22, files.size)
        files.forEach { file ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
            val texts = (0 until nodes.length).associate { i -> (nodes.item(i) as org.w3c.dom.Element).let { it.getAttribute("name") to it.textContent.trim('"', ' ') } }
            assertEquals("missing in ${file.parentFile?.name}", emptySet<String>(), names.filter { texts[it].isNullOrBlank() }.toSet())
        }
        assertEquals("tools without keywords", emptyList<Tool>(), allToolHits().map { it.tool }.filter { it !in TOOL_KEYWORDS })
    }

    @Test fun examplesFindTools() {
        val all = allToolHits()
        assertTrue(searchExamples().size >= 4)
        searchExamples().forEach { assertTrue(it, searchTools(all, it).isNotEmpty()) }
    }

    private fun examplesGoTo() {
        val expected = listOf(Tool.Adsb, Tool.Ais, Tool.Sferics, Tool.ProtoView, Tool.Ism, Tool.Gsmr)
        val all = allToolHits()
        assertEquals(expected, searchExamples().map { searchTools(all, it).first().tool })
    }

    @Test @Config(qualifiers = "en") fun examplesEn() = examplesGoTo()
    @Test @Config(qualifiers = "ar") fun examplesAr() = examplesGoTo()
    @Test @Config(qualifiers = "cs") fun examplesCs() = examplesGoTo()
    @Test @Config(qualifiers = "de") fun examplesDe() = examplesGoTo()
    @Test @Config(qualifiers = "es") fun examplesEs() = examplesGoTo()
    @Test @Config(qualifiers = "fr") fun examplesFr() = examplesGoTo()
    @Test @Config(qualifiers = "hi") fun examplesHi() = examplesGoTo()
    @Test @Config(qualifiers = "in") fun examplesIn() = examplesGoTo()
    @Test @Config(qualifiers = "it") fun examplesIt() = examplesGoTo()
    @Test @Config(qualifiers = "ja") fun examplesJa() = examplesGoTo()
    @Test @Config(qualifiers = "ko") fun examplesKo() = examplesGoTo()
    @Test @Config(qualifiers = "nl") fun examplesNl() = examplesGoTo()
    @Test @Config(qualifiers = "pl") fun examplesPl() = examplesGoTo()
    @Test @Config(qualifiers = "pt") fun examplesPt() = examplesGoTo()
    @Test @Config(qualifiers = "ro") fun examplesRo() = examplesGoTo()
    @Test @Config(qualifiers = "ru") fun examplesRu() = examplesGoTo()
    @Test @Config(qualifiers = "sv") fun examplesSv() = examplesGoTo()
    @Test @Config(qualifiers = "th") fun examplesTh() = examplesGoTo()
    @Test @Config(qualifiers = "tr") fun examplesTr() = examplesGoTo()
    @Test @Config(qualifiers = "uk") fun examplesUk() = examplesGoTo()
    @Test @Config(qualifiers = "vi") fun examplesVi() = examplesGoTo()
    @Test @Config(qualifiers = "zh-rCN") fun examplesZhcn() = examplesGoTo()

    @Test @Config(qualifiers = "en") fun aWholeKeywordBeatsTheBeginningOfAName() {
        assertEquals(Tool.Tpms, searchTools(allToolHits(), "car").first().tool)
        assertTrue(searchTools(allToolHits(), "DCS").none { it.tool == Tool.Listen })
    }

    @Test fun typingKeepsTheBestAnswerInSight() {
        search("", null)
        "avion".forEach { compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput(it.toString()); tick(3) }
        compose.onNodeWithText(searchTools(allToolHits(), "avion").first().title).assertIsDisplayed()
    }

    @Test fun anExampleLeavesTheCursorAtItsEnd() {
        search("zzzzqx", null)
        compose.onNodeWithText("orage").performClick()
        tick()
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("s")
        tick()
        assertTrue(shows("orages"))
    }

    private fun search(query: String, radio: SdrDevice?) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings()) { ToolSearchContent({ _, _ -> }, {}, initialQuery = query, radio = radio) }
        }
        tick()
    }

    @Test fun marksToolsTheRadioCannotRun() {
        val radio = SdrDevice("RTL-SDR", null, SdrKind.RtlSdr)
        assertFalse(sdrCompatible(Tool.Glass, radio))
        search("looking glass", radio)
        assertTrue("still listed", shows("Looking Glass"))
        assertTrue("and marked", shows(S(R.string.search_not_on_radio, "RTL-SDR")))
    }

    @Test fun noMarkWithoutARadio() {
        search("looking glass", null)
        assertTrue(shows("Looking Glass"))
        assertFalse(shows(S(R.string.search_not_on_radio, "RTL-SDR")))
    }

    @Test fun exampleIsTappable() {
        search("zzzzqx", null)
        compose.onNodeWithText("orage").performClick()
        tick()
        assertTrue(shows("Sferics"))
    }

    private fun openWithoutRadio(tool: Tool) {
        Scenario.sdrDevice.value = null
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        val now = System.currentTimeMillis()
        // A report already read: the page has nothing to fetch.
        vm.tools.propagation.setForTest(PropagationReport(listOf(Ionosonde("DB049", "Dourbes, Belgium", 50.1, 4.6, now, 6.4, 22.3, 241.0, 90.0)), 2.33, now, 151.0, now))
        vm.navigate { NavState(Network.Sdr, Page.ToolPage(tool)) }
        compose.mainClock.autoAdvance = false
        compose.setContent { com.allnetworktools.ui.AntApp(vm) }
        tick(20)
    }

    @Test fun propagationOpensWithoutARadio() {
        openWithoutRadio(Tool.Propagation)
        assertFalse(shows(S(R.string.plug_in_a_hackrf)))
        assertTrue(shows(S(R.string.prop_bands)))
    }

    @Test fun listeningToolsStillAskForARadio() {
        openWithoutRadio(Tool.Adsb)
        assertTrue(shows(S(R.string.plug_in_a_hackrf)))
    }

    @Test fun onlyPropagationNeedsNoRadio() {
        assertEquals(listOf(Tool.Gamepads, Tool.Propagation).sorted(), Tool.entries.filter { it.network == Network.Sdr && !it.needsSdrRadio })
        assertFalse(Tool.WifiScan.needsSdrRadio)
        SdrKind.entries.forEach { assertTrue(it.name, sdrCompatible(Tool.Propagation, SdrDevice(it.label, null, it))) }
    }

    @Test fun onboardingCountsTheRealPermissions() {
        assertEquals(S(R.string.onboarding_ready), permissionsSummary(3, 3))
        assertEquals(S(R.string.onboarding_some_left, 1, 3), permissionsSummary(1, 3))
        assertTrue(permissionsSummary(1, 3).let { "1" in it && "3" in it })
    }
}
