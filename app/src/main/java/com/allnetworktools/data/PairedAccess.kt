package com.allnetworktools.data

import com.allnetworktools.R
import com.allnetworktools.ui.theme.Sym
import com.allnetworktools.util.S

/** What a paired device may read or do on this phone. */
enum class PairedRight(val icon: String, private val label: Int) {
    Contacts(Sym.Contacts, R.string.pa_right_contacts),
    Messages(Sym.Sms, R.string.pa_right_messages),
    Notifications(Sym.Notifications, R.string.pa_right_notifications),
    Input(Sym.Keyboard, R.string.pa_right_input),
    Calls(Sym.Call, R.string.pa_right_calls),
    Files(Sym.Description, R.string.pa_right_files),
    Internet(Sym.WifiTethering, R.string.pa_right_internet),
    Audio(Sym.MusicNote, R.string.pa_right_audio),
    ;

    val title: String get() = S(label)
}

/** One paired device, what it may do, and what that means. */
data class PairedAudit(val device: BondedDevice, val rights: Set<PairedRight>, val checks: List<SecCheck>) {
    val worst: CheckLevel get() = checks.minOfOrNull { it.level.ordinal }?.let { CheckLevel.entries[it] } ?: CheckLevel.Good
}

/**
 * Who has access to what among the devices paired with this phone. Android does not tell apps which accesses were
 * granted (contacts, messages): they are inferred from what each device is (its class) and the services it announced
 * when paired (the UUIDs Android keeps), such as a car kit's phonebook and message clients.
 */
object PairedAccess {
    // 16-bit service UUIDs (Bluetooth assigned numbers).
    const val OBEX_PUSH = 0x1105
    const val OBEX_FTP = 0x1106
    const val HSP = 0x1108
    const val A2DP_SINK = 0x110B
    const val PANU = 0x1115
    const val HFP_HF = 0x111E
    const val HID = 0x1124
    const val PBAP_PCE = 0x112E
    const val HSP_HS = 0x1131
    /** Message Notification Server: run by a message client (a car reading SMS). */
    const val MAP_MNS = 0x1133
    const val HOGP = 0x1812
    private val LeAudio = setOf(0x184E, 0x1850, 0x1853, 0x1854)

    /** Car makes and car kit brands, for a car that gave no class of device. */
    private val CarWords = listOf(
        "car", "auto", "voiture", "peugeot", "renault", "r-link", "citroen", "citroën", "ds ", "opel", "fiat", "jeep", "toyota",
        "lexus", "volkswagen", "vw ", "skoda", "seat", "cupra", "audi", "bmw", "mini ", "mercedes", "mb bluetooth", "ford", "sync",
        "kia", "hyundai", "nissan", "mazda", "mzd", "honda", "dacia", "tesla", "volvo", "uconnect", "parrot", "pioneer", "kenwood",
        "alpine", "suzuki", "mitsubishi",
    )
    private val WatchWords = listOf("watch", "band", "fitbit", "garmin", "amazfit", "suunto", "coros", "fenix", "forerunner", "venu", "versa")

    private fun named(name: String, words: List<String>): Boolean {
        val n = " ${name.lowercase()} "
        return words.any { w -> if (w.endsWith(' ')) n.contains(" $w") else Regex("(^|[^a-z])${Regex.escape(w)}([^a-z]|$)").containsMatchIn(n) }
    }

    fun isCar(d: BondedDevice): Boolean =
        d.deviceClass == BtClass.CAR_AUDIO || d.deviceClass == BtClass.HANDSFREE || (d.deviceClass == null && named(d.name, CarWords))

    fun isWatch(d: BondedDevice): Boolean {
        val major = d.deviceClass?.let(BtClass::major)
        return major == BtClass.WEARABLE || (major == null || major == BtClass.HEALTH) && named(d.name, WatchWords)
    }

    fun rights(d: BondedDevice): Set<PairedRight> {
        val u = d.uuids.toSet()
        val major = d.deviceClass?.let(BtClass::major)
        val car = isCar(d)
        // Not the "HID" profile: Android only reports it when this phone is the keyboard of the other device.
        val input = major == BtClass.PERIPHERAL || HID in u || HOGP in u
        val audio = major == BtClass.AUDIO_VIDEO || A2DP_SINK in u || u.any { it in LeAudio } ||
            d.profiles.any { it == "A2DP" || it == "LE Audio" || it == "ASHA" }
        val calls = car || HFP_HF in u || HSP in u || HSP_HS in u || d.deviceClass == BtClass.HEADSET || "HFP" in d.profiles
        return buildSet {
            if (car || PBAP_PCE in u) add(PairedRight.Contacts)
            if (car || MAP_MNS in u) add(PairedRight.Messages)
            if (isWatch(d)) add(PairedRight.Notifications)
            if (input) add(PairedRight.Input)
            if (calls) add(PairedRight.Calls)
            if (OBEX_PUSH in u || OBEX_FTP in u || major == BtClass.COMPUTER || major == BtClass.PHONE) add(PairedRight.Files)
            if (PANU in u) add(PairedRight.Internet)
            if (audio) add(PairedRight.Audio)
        }
    }

    fun audit(d: BondedDevice): PairedAudit {
        val r = rights(d)
        val car = isCar(d)
        val forget = S(R.string.pa_forget_fix)
        val data = if (car) CheckLevel.Bad else CheckLevel.Warn
        val dataFix = if (car) S(R.string.pa_car_fix) else forget
        val checks = buildList {
            if (PairedRight.Contacts in r) {
                add(SecCheck(data, S(R.string.pa_contacts_title), S(if (car) R.string.pa_contacts_car_detail else R.string.pa_contacts_detail), dataFix))
            }
            // The same fix for both: given once.
            if (PairedRight.Messages in r) {
                add(SecCheck(data, S(R.string.pa_messages_title), S(if (car) R.string.pa_messages_car_detail else R.string.pa_messages_detail), dataFix.takeIf { PairedRight.Contacts !in r }))
            }
            if (PairedRight.Notifications in r) add(SecCheck(CheckLevel.Warn, S(R.string.pa_notif_title), S(R.string.pa_notif_detail), S(R.string.pa_notif_fix)))
            if (PairedRight.Input in r) add(SecCheck(CheckLevel.Warn, S(R.string.pa_input_title), S(R.string.pa_input_detail), S(R.string.pa_input_fix)))
            if (PairedRight.Calls in r) add(SecCheck(CheckLevel.Info, S(R.string.pa_calls_title), S(R.string.pa_calls_detail)))
            if (PairedRight.Files in r) add(SecCheck(CheckLevel.Info, S(R.string.pa_files_title), S(R.string.pa_files_detail)))
            if (PairedRight.Internet in r) add(SecCheck(CheckLevel.Info, S(R.string.pa_internet_title), S(R.string.pa_internet_detail)))
            when {
                r.isEmpty() -> add(SecCheck(CheckLevel.Info, S(R.string.pa_unknown_title), S(R.string.pa_unknown_detail), forget))
                r == setOf(PairedRight.Audio) -> add(SecCheck(CheckLevel.Good, S(R.string.pa_audio_title), S(R.string.pa_audio_detail)))
            }
        }.sortedBy { it.level.ordinal }
        return PairedAudit(d, r, checks)
    }
}
