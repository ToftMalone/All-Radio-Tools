package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.Gsmr
import com.allnetworktools.data.sdr.GsmrCell
import com.allnetworktools.data.sdr.GsmrReceiver
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.S
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope

/** A GSM-R cell with when it was last heard. */
data class GsmrSeen(val cell: GsmrCell, val lastMs: Long)

/**
 * GSM-R, the railway's GSM: every cell of the 921–925 MHz band in range, read from its broadcast channel (frequency,
 * BSIC, operator, location area, cell identity, neighbours). Nothing addressed to a train is read.
 */
class GsmrController(repo: SdrRepository, scope: CoroutineScope, onAcquire: () -> Unit = {}) :
    SdrRxController(repo, scope, onAcquire, SdrGain(listOf(16, 24, 32, 40), 32, listOf(20, 30, 40), 30, amp = true), "sdr-gsmr") {
    var cells by mutableStateOf<List<GsmrSeen>>(emptyList())
        private set

    override val sampleRate = GsmrReceiver.SAMPLE_RATE
    override val free = FreeFrequency(GsmrReceiver.CENTER_HZ)
    override fun tuneHz() = free.nominalHz

    override fun newSink(): SdrSink {
        cells = emptyList()
        val got = ArrayList<List<GsmrCell>>()
        val rx = GsmrReceiver(free.effectiveHz, { synchronized(got) { got += it } })
        return object : SdrSink {
            override fun feed(buf: ByteArray, len: Int) = rx.feed(buf, len)
            override fun tick(nowMs: Long) {
                val add = synchronized(got) { got.toList().also { got.clear() } }
                if (add.isNotEmpty()) post { add.forEach { merge(it, nowMs) } }
            }
        }
    }

    /** One capture's cells into the list: a cell is its channel and BSIC; what a capture did not read is kept. */
    private fun merge(list: List<GsmrCell>, nowMs: Long) {
        var all = cells
        for (c in list) {
            val old = all.firstOrNull { it.cell.arfcn == c.arfcn && it.cell.bsic == c.bsic }?.cell
            val m = if (old == null) c else c.copy(
                lai = c.lai ?: old.lai, cellId = c.cellId ?: old.cellId, barred = c.barred ?: old.barred,
                neighbours = (old.neighbours + c.neighbours).distinct().sorted(), si = old.si + c.si,
            )
            all = listOf(GsmrSeen(m, nowMs)) + all.filter { !(it.cell.arfcn == c.arfcn && it.cell.bsic == c.bsic) }
        }
        cells = all.sortedByDescending { it.cell.levelDb }.take(MAX)
    }

    internal fun setForTest(list: List<GsmrCell>) { merge(list, 1_781_000_000_000L); markRunningForTest() }

    companion object { const val MAX = 40 }
}

@Composable
fun GsmrTool(vm: MainViewModel) {
    val c = vm.tools.gsmr
    val device by vm.sdrDevice.collectAsStateWithLifecycle()
    val time = remember { DateFormat.getTimeInstance(DateFormat.MEDIUM) }
    val op = c.cells.firstNotNullOfOrNull { s -> s.cell.lai?.let { Gsmr.operatorName(it.mcc, it.mnc) } }
    PageColumn {
        HeroCard {
            Text(if (c.cells.isEmpty()) "GSM-R" else S(R.string.gsmr_cell_count, c.cells.size.toString()), style = rf(24, 30, 600))
            Text(op ?: "921–925 MHz", style = rf(14, 20, tnum = true))
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.starting -> HeroChip(S(R.string.starting_the_hackrf), AntTheme.net.fair, blink = true)
                    c.running -> HeroChip(S(R.string.gsmr_scanning), AntTheme.net.good, blink = true)
                    device == null -> HeroChip(S(R.string.no_hackrf_plugged_in), AntTheme.net.poor)
                    else -> HeroChip(S(R.string.ready, device!!.name), AntTheme.net.good)
                }
            }
        }
        val d = device
        if (c.running || c.starting) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.start_receiving), Sym.PlayArrow, enabled = d != null) { d?.let(c::start) }
        val tab = ToolTabRow("GsmrTool0", map = false)
        if (tab == ToolTab.Main) {
            if (c.cells.isEmpty()) ReceiveEmpty(c.running || c.starting, Sym.CellTower, S(R.string.gsmr_none_yet), S(R.string.gsmr_none_yet_body))
            else SectionCard {
                c.cells.forEachIndexed { i, (cell, at) ->
                    if (i > 0) Hairline()
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text("ARFCN ${cell.arfcn} · ${"%.1f".format(Locale.getDefault(), cell.hz / 1e6)} MHz · BSIC ${cell.bsic}", style = rf(15, 20, 600))
                        val lai = cell.lai
                        if (lai != null) Text(
                            listOfNotNull(
                                Gsmr.operatorName(lai.mcc, lai.mnc), "%d-%0${lai.mncDigits}d".format(lai.mcc, lai.mnc),
                                S(R.string.gsmr_area, lai.lac.toString(), cell.cellId?.toString() ?: "?"),
                                if (cell.barred == true) S(R.string.gsmr_barred) else null,
                            ).joinToString(" · "),
                            style = rf(13, 18, tnum = true),
                        )
                        if (cell.neighbours.isNotEmpty()) Text(S(R.string.gsmr_neighbours, cell.neighbours.joinToString(", ")), style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant)
                        Text(
                            listOf("%.0f dB".format(Locale.getDefault(), cell.levelDb), cell.si.sorted().joinToString(" "), time.format(Date(at))).filter { it.isNotEmpty() }.joinToString(" · "),
                            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        if (tab == ToolTab.Settings) {
            SectionCard {
                Column {
                    FreeFrequencySettings(c.free, c.running || c.starting)
                    GainSettings(c.gain) { c.applyGains() }
                }
            }
            NoteCard(S(R.string.gsmr_how))
        }
    }
}
