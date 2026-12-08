package com.allnetworktools.ui.pages.sdr

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.allnetworktools.MainViewModel
import com.allnetworktools.R
import com.allnetworktools.data.sdr.ListenMode
import com.allnetworktools.data.sdr.SdrDevice
import com.allnetworktools.data.sdr.SdrRepository
import com.allnetworktools.data.web.WebConsoleServer
import com.allnetworktools.ui.components.IconCircleButton
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.pages.PageColumn
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.StartButton
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The web console: a page served on the local network from which a computer drives the Listen tool — its spectrum and
 * waterfall, tuning, mode, volume and squelch, the RDS and digital voice it decodes, and its sound.
 */
class WebConsoleController(private val app: Context, private val repo: SdrRepository, private val scope: CoroutineScope, private val listen: () -> ListenController) {
    var running by mutableStateOf(false)
        private set
    var url by mutableStateOf<String?>(null)
        private set
    var clients by mutableIntStateOf(0)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    private var server: WebConsoleServer? = null
    private var jobs = emptyList<Job>()
    @Volatile private var device: SdrDevice? = null
    private val audio = ArrayBlockingQueue<ByteArray>(40)

    fun start() {
        if (running) return
        error = null
        val s = WebConsoleServer(
            page = { runCatching { app.assets.open("console.html").use { it.readBytes() } }.getOrDefault(ByteArray(0)) },
            onText = { msg -> scope.launch { command(msg) } },
            onClients = { n -> scope.launch { clients = n } },
        )
        val port = try { s.start() } catch (e: Exception) { error = S(R.string.wc_no_port); return }
        server = s
        running = true
        url = "http://${localIp() ?: "127.0.0.1"}:$port/?t=${s.token}"
        val l = listen()
        // Sound at 25 kHz mono, 16 bits, in 40 ms pieces; dropped rather than late when the network lags.
        val pcm = java.io.ByteArrayOutputStream()
        var half = false
        l.remoteAudio = { b, n ->
            if (clients > 0) {
                for (i in 0 until n) {
                    half = !half
                    if (!half) continue
                    val v = ((b[2 * i] + b[2 * i + 1]) * 0.5f * 32_000f).toInt().coerceIn(-32_768, 32_767)
                    pcm.write(v and 0xFF); pcm.write(v shr 8)
                }
                if (pcm.size() >= 2_000) { audio.offer(pcm.toByteArray()); pcm.reset() }
            }
        }
        jobs = listOf(
            scope.launch { repo.device.collect { device = it } },
            scope.launch(Dispatchers.IO) {
                while (isActive) audio.poll(200, TimeUnit.MILLISECONDS)?.let { server?.sendBinary(it) }
            },
            scope.launch {
                while (isActive) {
                    if (clients > 0) server?.sendText(state())
                    delay(140)
                }
            },
        )
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        listen().remoteAudio = null
        server?.stop()
        server = null
        audio.clear()
        running = false; url = null; clients = 0
    }

    /** What the page shows, every 140 ms: the Listen tool's state and its latest spectrum. */
    internal fun state(): String {
        val l = listen()
        val o = JSONObject()
        o.put("t", "state")
        o.put("run", l.running); o.put("starting", l.starting); o.put("err", l.error ?: JSONObject.NULL)
        o.put("device", device?.name ?: JSONObject.NULL)
        o.put("hz", l.frequencyHz); o.put("mode", l.mode.name)
        o.put("modes", org.json.JSONArray(ListenMode.entries.map { JSONObject().put("id", it.name).put("label", it.label) }))
        o.put("vol", l.volume.toDouble()); o.put("sq", l.squelch.toDouble()); o.put("sqMin", ListenController.SQUELCH_MIN.toDouble())
        o.put("level", l.levelDb.toDouble())
        o.put("center", l.centerHz + l.frameOffsetHz); o.put("span", l.viewSpanHz)
        l.rds?.let { r -> o.put("ps", r.ps.ifEmpty { r.psPartial }); o.put("rt", r.radioText) }
        o.put("stereo", l.stereo)
        l.dvCall?.let { o.put("dv", it.first) }
        l.spectrum?.let { db -> o.put("db", org.json.JSONArray(db.map { Math.round(it * 10) / 10.0 })) }
        return o.toString()
    }

    private fun command(msg: String) {
        val o = runCatching { JSONObject(msg) }.getOrNull() ?: return
        val l = listen()
        when (o.optString("cmd")) {
            "start" -> if (!l.running && !l.starting) device?.let { l.start(it) }
            "stop" -> l.stop()
            "tune" -> o.optLong("hz").takeIf { it in 100_000L..6_000_000_000L }?.let { l.tune(it) }
            "step" -> l.step(if (o.optInt("dir") < 0) -1 else 1)
            "mode" -> ListenMode.entries.firstOrNull { it.name == o.optString("mode") }?.let { l.chooseMode(it) }
            "volume" -> l.setVolumeLevel(o.optDouble("v", 0.8).toFloat().coerceIn(0f, 1f))
            "squelch" -> l.setSquelchLevel(o.optDouble("v", ListenController.SQUELCH_MIN.toDouble()).toFloat().coerceIn(ListenController.SQUELCH_MIN, -5f))
        }
    }

    internal fun setForTest(u: String, n: Int) { url = u; clients = n; running = true }

    companion object {
        /** The phone's address on the local network (Wi-Fi or its own hotspot). */
        fun localIp(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else if (it.name.contains("ap") || it.name.startsWith("swlan")) 1 else 2 }
                .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress } }
                .firstOrNull()?.hostAddress
        }.getOrNull()
    }
}

@Composable
fun WebConsoleTool(vm: MainViewModel) {
    val c = vm.tools.webConsole
    val l = vm.tools.listen
    val clip = LocalClipboardManager.current
    PageColumn {
        HeroCard {
            Text(if (c.running) P(R.plurals.p_wc_clients, c.clients, c.clients) else S(R.string.wc_off), style = gs(30, 36, 500))
            Text(
                if (l.running) "${S(R.string.listen_title)} · %.3f MHz · %s".format(Locale.getDefault(), l.frequencyHz / 1e6, l.mode.label) else S(R.string.wc_listen_off),
                style = rf(14, 20, tnum = true),
            )
            Row(Modifier.padding(top = 12.dp)) {
                when {
                    c.error != null -> HeroChip(c.error!!, AntTheme.net.poor)
                    c.running -> HeroChip(S(R.string.wc_serving), AntTheme.net.good, blink = c.clients > 0)
                    else -> HeroChip(S(R.string.wc_ready), AntTheme.net.fair)
                }
            }
        }
        if (c.running) StartButton(S(R.string.stop), Sym.Stop) { c.stop() }
        else StartButton(S(R.string.wc_start), Sym.PlayArrow) { c.start() }
        val u = c.url
        if (u != null) {
            SectionCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(S(R.string.wc_address), style = rf(13, 18, 600), color = cs.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(u, Modifier.weight(1f), style = rf(16, 22, 600, tnum = true), color = AntTheme.accent.accent)
                        IconCircleButton(Sym.ContentCopy, { clip.setText(AnnotatedString(u)) }, label = S(R.string.wc_copy))
                    }
                    Text(S(R.string.wc_address_note), style = rf(12, 16), color = cs.onSurfaceVariant)
                }
            }
        }
        SectionCard {
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Symbol(Sym.Info, size = 22.dp, tint = AntTheme.accent.accent)
                Text(S(R.string.wc_how_it_works), Modifier.fillMaxWidth(), style = rf(13, 18), color = cs.onSurfaceVariant)
            }
        }
    }
}
