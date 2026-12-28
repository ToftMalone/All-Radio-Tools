package com.allnetworktools.ui.pages.bt

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.BluetoothSnapshot
import com.allnetworktools.data.PairedAccess
import com.allnetworktools.data.PairedRight
import com.allnetworktools.ui.LocalActions
import com.allnetworktools.ui.components.Hairline
import com.allnetworktools.ui.components.LeadingIcon
import com.allnetworktools.ui.components.NoteCard
import com.allnetworktools.ui.components.SectionCard
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.components.wideScreen
import com.allnetworktools.ui.pages.PagePanes
import com.allnetworktools.ui.pages.wifi.levelColor
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.cs
import com.allnetworktools.ui.theme.gs
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.ui.tools.BtnKind
import com.allnetworktools.ui.tools.HeroCard
import com.allnetworktools.ui.tools.HeroChip
import com.allnetworktools.ui.tools.ToolButton
import com.allnetworktools.ui.tools.ToolButtons
import com.allnetworktools.ui.tools.ToolEmpty
import com.allnetworktools.util.P
import com.allnetworktools.util.S

/** The devices paired with this phone, riskiest first, with what each may read or do; a tap opens its page. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PairedAccessTool(bt: BluetoothSnapshot, onOpen: (String) -> Unit) {
    val actions = LocalActions.current
    val audits = remember(bt) {
        bt.bonded.map(PairedAccess::audit)
            .sortedWith(compareBy({ it.worst.ordinal }, { !it.device.connected }, { it.device.name.lowercase() }))
    }
    val contacts = audits.count { PairedRight.Contacts in it.rights || PairedRight.Messages in it.rights }
    val input = audits.count { PairedRight.Input in it.rights }
    val wide = wideScreen
    PagePanes(left = {
        HeroCard {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                com.allnetworktools.ui.components.RollingText(audits.size.toString(), style = gs(56, 60, 500, -1.5f, tnum = true))
                Text(P(R.plurals.p_pa_paired, audits.size), Modifier.padding(bottom = 8.dp), style = rf(18, 24, 500))
            }
            if (audits.isNotEmpty()) {
                FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (contacts > 0) HeroChip(P(R.plurals.p_pa_contacts, contacts, contacts), cs.error)
                    if (input > 0) HeroChip(P(R.plurals.p_pa_input, input, input), AntTheme.net.fair)
                    if (contacts == 0 && input == 0) HeroChip(S(R.string.no_risk), AntTheme.net.good)
                }
            }
            ToolButtons(
                ToolButton(S(R.string.bluetooth_settings), Sym.Settings, BtnKind.Outline) { actions.openBluetoothSettings() },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
        if (wide) NoteCard(S(R.string.pa_note))
    }, right = {
        if (audits.isEmpty()) {
            ToolEmpty(Sym.Key, S(R.string.pa_none_title), S(R.string.pa_none_body), null)
        } else {
            SectionCard(padding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp)) {
                audits.forEachIndexed { i, a ->
                    key(a.device.address) {
                        if (i > 0) Hairline()
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onOpen(a.device.address) }.padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            LeadingIcon(a.device.icon, AntTheme.accent.container, AntTheme.accent.onContainer, 40.dp, RoundedCornerShape(12.dp), 22.dp)
                            Column(Modifier.weight(1f)) {
                                Text(a.device.name, style = rf(15, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val rights = PairedRight.entries.filter { it in a.rights }.joinToString(", ") { it.title }
                                Text(
                                    listOf(a.device.kind, rights.ifEmpty { S(R.string.pa_unknown_title) }).joinToString(" · "),
                                    style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val col = levelColor(a.worst)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(8.dp).clip(CircleShape).background(col))
                                Text(a.worst.label, style = rf(13, 18, 600), color = col)
                            }
                            Symbol(Sym.ChevronRight, size = 20.dp, tint = cs.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        if (!wide) NoteCard(S(R.string.pa_note))
    })
}

/** The paired device page's section: what this device may read or do, and what to do about it. */
@Composable
fun PairedAccessSection(audit: com.allnetworktools.data.PairedAudit) {
    com.allnetworktools.ui.pages.wifi.CheckList(S(R.string.pa_access), audit.checks)
}
