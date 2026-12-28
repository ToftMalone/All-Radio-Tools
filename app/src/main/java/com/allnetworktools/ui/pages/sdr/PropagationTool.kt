package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.net.BandState
import com.allnetworktools.data.net.Ionosonde
import com.allnetworktools.data.net.Propagation
import com.allnetworktools.data.net.PropagationReport
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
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
import kotlinx.coroutines.launch

/** The propagation report, fetched on opening and on demand; kept for the session. */
class PropagationController(private val scope: CoroutineScope) {
    var report by mutableStateOf<PropagationReport?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    fun refresh() {
        if (loading) return
        loading = true
        scope.launch {
            val r = Propagation.fetch()
            if (r != null) report = r
            failed = r == null
            loading = false
        }
    }

    internal fun setForTest(r: PropagationReport) { report = r; failed = false; loading = false }
}

@Composable
private fun stateColor(s: BandState) = when (s) { BandState.Open -> AntTheme.net.good; BandState.Short -> AntTheme.net.fair; BandState.Closed -> AntTheme.net.poor }

@Composable
fun PropagationTool(vm: MainViewModel) {
    val c = vm.tools.propagation
    LaunchedEffect(Unit) { val r = c.report; if (r == null || System.currentTimeMillis() - r.fetchedMs > 15 * 60_000L) c.refresh() }
    val here = remember { runCatching { vm.lastKnownLocation() }.getOrNull() }
    val time = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    val r = c.report
    val now = r?.fetchedMs ?: System.currentTimeMillis()
    val near = r?.let { Propagation.nearest(it.stations, here?.latitude, here?.longitude, now) } ?: emptyList()
    val ref = near.firstOrNull()
    // The state of the sun, shared by both sides: on the left in a wide window, under the bands in a single column.
    val sun = @Composable {
        if (r != null) SectionCard {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(S(R.string.prop_sun), style = rf(15, 20, 600))
                r.kp?.let { kp ->
                    val g = Propagation.gScale(kp)
                    Text("Kp %.2f".format(Locale.getDefault(), kp) + (if (g > 0) " · G$g" else "") + (r.kpAtMs?.let { " · " + time.format(Date(it)) } ?: ""), style = rf(13, 18, tnum = true))
                }
                r.flux?.let { Text(S(R.string.prop_flux, "%.0f".format(Locale.getDefault(), it)), style = rf(13, 18, tnum = true)) }
            }
        }
    }
    val wide = wideScreen
    PagePanes(
        left = {
            HeroCard {
                Text(ref?.muf?.let { "MUF %.1f MHz".format(Locale.getDefault(), it) } ?: S(R.string.prop_title), style = rf(24, 30, 600))
                Text(
                    listOfNotNull(ref?.name, ref?.let { s -> here?.let { "%.0f km".format(Locale.getDefault(), Propagation.distanceKm(it.latitude, it.longitude, s.lat, s.lon)) } }).joinToString(" · ").ifEmpty { "HF" },
                    style = rf(14, 20),
                )
                Row(Modifier.padding(top = 12.dp)) {
                    val kp = r?.kp
                    when {
                        c.loading -> HeroChip(S(R.string.prop_loading), AntTheme.net.fair, blink = true)
                        c.failed && r == null -> HeroChip(S(R.string.prop_failed), AntTheme.net.poor)
                        kp != null -> HeroChip(
                            S(when (Propagation.kpLevel(kp)) { 0 -> R.string.prop_quiet; 1 -> R.string.prop_unsettled; else -> R.string.prop_storm }, "%.1f".format(Locale.getDefault(), kp)),
                            when (Propagation.kpLevel(kp)) { 0 -> AntTheme.net.good; 1 -> AntTheme.net.fair; else -> AntTheme.net.poor },
                        )
                        else -> {}
                    }
                }
            }
            StartButton(S(R.string.prop_refresh), Sym.Refresh, enabled = !c.loading) { c.refresh() }
            if (wide || ref == null) {
                sun()
                if (r == null && !c.loading) com.allnetworktools.ui.tools.ToolEmpty(Sym.Public, S(R.string.prop_failed), S(R.string.prop_failed_body), null)
                NoteCard(S(R.string.prop_how))
            }
        },
        right = {
            if (ref != null) {
                SectionCard {
                    Text(S(R.string.prop_bands), style = rf(15, 20, 600))
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Propagation.BANDS.forEach { b ->
                            val st = Propagation.state(b, ref)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(10.dp).background(stateColor(st), CircleShape))
                                Text(b.name, style = rf(14, 20, 600, tnum = true), modifier = Modifier.padding(start = 10.dp).width(56.dp))
                                Text(
                                    S(when (st) { BandState.Open -> R.string.prop_open; BandState.Short -> R.string.prop_short; BandState.Closed -> R.string.prop_closed }),
                                    style = rf(13, 18), color = cs.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
            if (!wide) sun()
            if (near.isNotEmpty()) SectionCard {
                Text(S(R.string.prop_stations), style = rf(15, 20, 600))
                near.take(8).forEachIndexed { i, s ->
                    if (i > 0) Hairline()
                    StationRow(s, here?.let { Propagation.distanceKm(it.latitude, it.longitude, s.lat, s.lon) }, time)
                }
            }
            if (!wide) NoteCard(S(R.string.prop_how))
        },
        hasRight = ref != null,
    )
}

@Composable
private fun StationRow(s: Ionosonde, km: Double?, time: DateFormat) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Text(listOfNotNull(s.name, km?.let { "%.0f km".format(Locale.getDefault(), it) }).joinToString(" · "), style = rf(14, 20, 600))
        Text(
            listOfNotNull(
                s.muf?.let { "MUF %.1f MHz".format(Locale.getDefault(), it) }, s.foF2?.let { "foF2 %.1f MHz".format(Locale.getDefault(), it) },
                s.hmF2?.let { "hmF2 %.0f km".format(Locale.getDefault(), it) }, time.format(Date(s.atMs)),
            ).joinToString(" · "),
            style = rf(12, 16, tnum = true), color = cs.onSurfaceVariant,
        )
    }
}
