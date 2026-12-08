package com.allnetworktools.data

/** Why Bluetooth may stutter: it shares 2.4 GHz with Wi-Fi. [phoneOn24] when the phone's own Wi-Fi uses that band. */
data class BtCoexistence(val phoneOn24: Boolean, val loudNetworks: Int)

object BtCoexistenceAdvisor {
    /** A 2.4 GHz network louder than this, near the phone, takes a real share of the air. */
    const val LOUD_RSSI = -70
    /** This many loud networks make the band busy enough for Bluetooth to feel it. */
    const val CROWD = 6

    /**
     * Said only while a Bluetooth device is connected ([connected]): the phone's Wi-Fi on 2.4 GHz (the two radios take
     * turns on one antenna), or a crowd of loud 2.4 GHz networks around.
     */
    fun judge(connected: Boolean, wifiFrequency: Int?, scan: List<WifiAp>?): BtCoexistence? {
        if (!connected) return null
        val on24 = wifiFrequency != null && wifiFrequency > 0 && bandOf(wifiFrequency) == WifiBand.B24
        val loud = scan.orEmpty().count { it.band == WifiBand.B24 && it.rssi >= LOUD_RSSI }
        return if (on24 || loud >= CROWD) BtCoexistence(on24, loud) else null
    }
}
