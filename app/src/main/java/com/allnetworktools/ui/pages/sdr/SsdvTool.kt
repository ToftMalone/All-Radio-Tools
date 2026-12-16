package com.allnetworktools.ui.pages.sdr

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.HfAudioFront
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.AntFilterChip
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.pages.TopBarAction
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.util.Export
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import com.allnetworktools.data.sdr.Ssdv
import com.allnetworktools.data.sdr.SsdvReceiver

/** A balloon picture as far as it has come. */
class SsdvPicture(val callsign: String, val imageId: Int, val packets: Int, val complete: Boolean, val lastMs: Long, val bitmap: ImageBitmap, private val raw: Bitmap) {
    val key get() = "$callsign/$imageId"
    fun png(): ByteArray = ByteArrayOutputStream().also { raw.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

/** Frequencies where UKHAS balloons often send SSDV (70 cm, FSK RTTY). */
val SsdvFrequencies = listOf(434_150_000L, 434_200_000L, 434_250_000L, 434_450_000L)

/**
 * SSDV: the pictures high-altitude balloons send down, packet by packet, drawn as they come; a lost packet only
 * leaves its own blocks grey. Kept for the session.
 */
class SsdvController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-ssdv") {
    var pictures by mutableStateOf<List<SsdvPicture>>(emptyList())
        private set
    var packets by mutableIntStateOf(0)
        private set

    override val sampleRate = HfAudioFront.SAMPLE_RATE
    override val free = FreeFrequency(SsdvFrequencies.first(), 100.0, 1000.0)
    override fun tuneHz() = free.nominalHz - sampleRate / 4

    fun choose(hz: Long, device: com.allnetworktools.data.sdr.SdrDevice?) {
        val was = running
        if (was) stop()
        if (hz == free.nominalHz) free.reset() else free.set(hz)
        if (was && device != null) start(device)
    }

    override fun newSink(): SdrSink {
        val images = LinkedHashMap<String, Ssdv.Image>()
        val changed = HashSet<String>()
        var count = 0
        val rx = SsdvReceiver { p, h ->
            val img = Ssdv.imageFor(images, h, MAX)
            if (img != null) { img.feed(p, h); changed += "${h.callsign}/${h.imageId}"; count++ }
        }
        val front = HfAudioFront { r, i, n -> rx.feed(r, i, n) }
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = front.feed(buf, len)
            override fun outOfMemory() { images.clear(); changed.clear() }
            override fun tick(nowMs: Long) {
                // The pictures are drawn only for the page on screen, or once complete (B: battery).
                val shown = com.allnetworktools.data.sdr.ScreenShown.shows(com.allnetworktools.model.Tool.Ssdv)
                val ready = changed.filter { shown || images[it]?.complete == true }
                changed.removeAll(ready.toSet())
                val made = ready.mapNotNull { k -> images[k]?.let { picture(it, nowMs) } }
                val n = count
                post {
                    packets = n
                    if (made.isNotEmpty()) pictures = keep(made + pictures.filter { p -> made.none { it.key == p.key } })
                }
            }
        }
    }

    private fun picture(img: Ssdv.Image, now: Long): SsdvPicture {
        val b = Bitmap.createBitmap(img.pixels.copyOf(), img.width, img.height, Bitmap.Config.ARGB_8888)
        return SsdvPicture(img.callsign, img.imageId, img.packets.size, img.complete, now, b.asImageBitmap(), b)
    }

    /** The newest pictures, at most [MAX] and [Ssdv.MAX_KEPT_PIXELS] pixels of bitmaps (the newest always). */
    private fun keep(list: List<SsdvPicture>): List<SsdvPicture> {
        var px = 0L
        return list.take(MAX).filterIndexed { i, p -> px += p.bitmap.width.toLong() * p.bitmap.height; i == 0 || px <= Ssdv.MAX_KEPT_PIXELS }
    }

    internal fun setForTest(list: List<SsdvPicture>) { pictures = list; packets = list.sumOf { it.packets }; markRunningForTest() }

    companion object { const val MAX = 12 }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SsdvTool(vm: MainViewModel) {
    val c = vm.tools.ssdv
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val actions = LocalActions.current
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    PageColumn {
        HeroCard {
            Text(if (c.pictures.isEmpty()) "SSDV" else P(R.plurals.p_ssdv_pictures, c.pictures.size, c.pictures.size), style = rf(24, 30, 600))
            Text("${"%.3f".format(Locale.getDefault(), c.free.effectiveHz / 1e6)} MHz", style = rf(14, 20, tnum = true))
            if (c.packets > 0) Text(P(R.plurals.p_ssdv_packets, c.packets, c.packets), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.ssdv_waiting), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("SsdvTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.pictures.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.PhotoCamera, S(R.string.ssdv_none_yet), S(R.string.ssdv_none_yet_body))
            else c.pictures.forEach { p ->
                SectionCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Image(p.bitmap, null, Modifier.fillMaxWidth().aspectRatio(p.bitmap.width.toFloat() / maxOf(p.bitmap.height, 1)).clip(RoundedCornerShape(12.dp)))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                listOf(p.callsign, "#${p.imageId}", time.format(Date(p.lastMs)), P(R.plurals.p_ssdv_packets, p.packets, p.packets), if (p.complete) S(R.string.ssdv_complete) else S(R.string.ssdv_partial)).joinToString(" · "),
                                Modifier.weight(1f), style = rf(13, 18, tnum = true), color = cs.onSurfaceVariant,
                            )
                            com.allnetworktools.ui.components.IconCircleButton(Sym.Download, {
                                val png = p.png()
                                actions.saveFile("ssdv-${p.callsign}-${p.imageId}-${Export.stamp(p.lastMs)}.png", "image/png") { png }
                            }, size = 36.dp, tint = AntTheme.accent.accent, label = S(R.string.wefax_save))
                        }
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(S(R.string.frequency), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SsdvFrequencies.forEach { hz -> AntFilterChip("${"%.3f".format(Locale.getDefault(), hz / 1e6)} MHz", c.free.effectiveHz == hz, { if (!c.starting) c.choose(hz, device) }) }
                    }
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            HowCard(S(R.string.ssdv_how))
        }
    }
}
