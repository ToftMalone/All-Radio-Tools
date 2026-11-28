package com.allnetworktools.data

/** How much a Bluetooth device looks like the serial module of a card skimmer. */
enum class SkimmerRisk { High, Medium, Low }

enum class SkimmerReason { ModuleName, ModuleMaker, NoClass, BleModule }

data class SkimmerVerdict(val risk: SkimmerRisk, val reasons: List<SkimmerReason>)

/**
 * Card skimmers hidden in fuel pumps and cash machines send the card data out through cheap Bluetooth serial modules
 * (HC-05, HC-06, RN-42, JDY…), which keep their factory name, their maker's address block and no device class. The same
 * signs as in the Bluetana study (UC San Diego, 2019) and SparkFun's Skimmer Scanner. Such modules are also in hobby
 * and industrial gear: a match near a pump or a cash machine is what is suspicious.
 */
object Skimmers {
    /** Factory names of Bluetooth Classic serial modules. */
    private val ClassicNames = listOf(
        Regex("^HC-0[3-9]"), Regex("^linvor$", RegexOption.IGNORE_CASE), Regex("^RNBT-[0-9A-F]{4}$"), Regex("^RN4[12]"),
        Regex("^BT04"), Regex("^JDY-"), Regex("^SPP-?CA", RegexOption.IGNORE_CASE), Regex("^BOLUTEK", RegexOption.IGNORE_CASE),
        Regex("^Free2move", RegexOption.IGNORE_CASE), Regex("^BT_?UART", RegexOption.IGNORE_CASE), Regex("^SerialBT", RegexOption.IGNORE_CASE),
        Regex("^ESP32[-_ ]?SPP", RegexOption.IGNORE_CASE),
    )

    /** Factory names of BLE serial modules (HM-10 and its clones). */
    private val BleNames = listOf(
        Regex("^HMSoft$"), Regex("^BT05"), Regex("^MLT-BT05"), Regex("^JDY-[0-9]"), Regex("^DSD TECH"), Regex("^AT-09"), Regex("^CC41-A"),
    )

    /** Address blocks of the makers of these modules (Guangzhou HC, Roving Networks, and the clones' common ones). */
    private val ModuleOuis = setOf(
        "98:D3:31", "98:D3:32", "98:D3:33", "98:D3:34", "98:D3:35", "98:D3:36", "98:D3:37", "98:D3:41", "98:D3:51", "98:D3:61", "98:D3:71", "98:D3:91",
        "00:06:66", "00:14:03", "00:21:13", "20:16:04", "20:15:10", "20:17:01", "00:18:E4", "00:18:E5", "00:12:6F", "00:13:EF",
    )

    /** [name] as broadcast, [address] (AA:BB:…), [deviceClass] the Classic class of device (0 or null when none). */
    fun assess(name: String?, address: String, deviceClass: Int?, ble: Boolean): SkimmerVerdict? {
        val reasons = ArrayList<SkimmerReason>()
        val n = name?.trim().orEmpty()
        val nameHit = n.isNotEmpty() && (if (ble) BleNames else ClassicNames).any { it.containsMatchIn(n) }
        if (nameHit) reasons += if (ble) SkimmerReason.BleModule else SkimmerReason.ModuleName
        val ouiHit = address.uppercase().take(8) in ModuleOuis
        if (ouiHit) reasons += SkimmerReason.ModuleMaker
        // A phone, a headset or a car says what it is; a bare serial module has class 0x1F00 (uncategorised) or none.
        val noClass = !ble && (deviceClass == null || deviceClass == 0 || (deviceClass and 0x1F00) == 0x1F00)
        if (noClass && (nameHit || ouiHit)) reasons += SkimmerReason.NoClass
        val risk = when {
            nameHit && (ouiHit || noClass) -> SkimmerRisk.High
            nameHit || (ouiHit && noClass) -> SkimmerRisk.Medium
            ouiHit -> SkimmerRisk.Low
            else -> return null
        }
        return SkimmerVerdict(risk, reasons)
    }
}
