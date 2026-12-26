package com.allnetworktools.ui.pages.sdr

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allnetworktools.R
import com.allnetworktools.data.sdr.RadioSound
import com.allnetworktools.data.sdr.SoundMute
import com.allnetworktools.ui.components.Symbol
import com.allnetworktools.ui.theme.AntTheme
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.ui.theme.rf
import com.allnetworktools.util.S

/** Why the radio's sound is muted, and a tap to turn it on again; nothing while it is heard. */
@Composable
internal fun SoundMutedRow(sound: RadioSound, modifier: Modifier = Modifier) {
    val why = sound.muted ?: return
    val acc = AntTheme.accent
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(acc.container)
            .clickable(role = Role.Button) { sound.turnOn() }
            .semantics { liveRegion = LiveRegionMode.Polite }
            .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Symbol(Sym.VolumeUp, size = 22.dp, tint = acc.onContainer, description = null)
        Column(Modifier.weight(1f)) {
            Text(
                S(
                    when (why) {
                        SoundMute.Pause -> R.string.sound_muted_pause
                        SoundMute.OtherApp -> R.string.sound_muted_other_app
                        SoundMute.Unplugged -> R.string.sound_muted_unplugged
                        SoundMute.Refused -> R.string.sound_muted_refused
                    },
                ),
                style = rf(12, 16), color = acc.onContainer, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(S(R.string.sound_turn_on), style = rf(12, 16, 700), color = acc.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
