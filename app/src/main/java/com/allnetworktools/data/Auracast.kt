package com.allnetworktools.data

/** An Auracast (LE Audio broadcast) source heard advertising. */
data class AuracastBroadcast(
    /** The 24-bit Broadcast_ID. */
    val id: Int,
    /** The Broadcast Name (AD type 0x30), when sent. */
    val name: String?,
    /** A Broadcast Code (password) is needed to listen. */
    val encrypted: Boolean,
    /** Public Broadcast Profile qualities: standard (16 / 24 kHz) and high (48 kHz). */
    val standardQuality: Boolean,
    val highQuality: Boolean,
    /** Program info from the public metadata ("Gate 12 announcements"). */
    val program: String?,
    /** ISO 639-3 language code of the stream ("fra"). */
    val language: String?,
    /** Sent the Public Broadcast Announcement: an Auracast source (not only a raw LE Audio broadcast). */
    val auracast: Boolean,
) {
    val idHex: String get() = "%06X".format(id)
}

/**
 * LE Audio broadcasts from their extended advertising (Bluetooth Assigned Numbers and the Public Broadcast Profile):
 * service data 0x1852 (Broadcast Audio Announcement: the Broadcast_ID), 0x1856 (Public Broadcast Announcement:
 * features and metadata, which Auracast sources send), and the Broadcast Name, AD type 0x30.
 */
object Auracast {
    const val BROADCAST_NAME = 0x30
    const val BAA = 0x1852
    const val PBA = 0x1856

    fun parse(ads: List<AdStructure>): AuracastBroadcast? {
        val sd = Ad.serviceData(ads)
        val baa = sd[BAA]?.takeIf { it.size >= 3 } ?: return null
        val id = baa.u8(0) or (baa.u8(1) shl 8) or (baa.u8(2) shl 16)
        val name = ads.firstOrNull { it.type == BROADCAST_NAME }?.data?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
        val pba = sd[PBA]
        var program: String? = null
        var language: String? = null
        if (pba != null && pba.size >= 2) {
            val metaLen = pba.u8(1)
            var i = 2
            val end = minOf(pba.size, 2 + metaLen)
            // LTV entries: length (type + value), type, value.
            while (i < end) {
                val len = pba.u8(i)
                if (len == 0 || i + 1 + len > end) break
                val type = pba.u8(i + 1)
                val value = pba.copyOfRange(i + 2, i + 1 + len)
                when (type) {
                    0x03 -> program = String(value, Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
                    0x04 -> language = String(value, Charsets.US_ASCII).trim().takeIf { it.length == 3 }
                }
                i += 1 + len
            }
        }
        val features = pba?.takeIf { it.isNotEmpty() }?.u8(0) ?: 0
        return AuracastBroadcast(
            id, name, encrypted = features and 0x01 != 0, standardQuality = features and 0x02 != 0, highQuality = features and 0x04 != 0,
            program = program, language = language, auracast = pba != null,
        )
    }
}
