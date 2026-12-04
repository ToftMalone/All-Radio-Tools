package com.allnetworktools.data

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import com.allnetworktools.R
import com.allnetworktools.data.net.FirmwareCpe
import com.allnetworktools.data.net.Product
import com.allnetworktools.util.P
import com.allnetworktools.util.S
import java.util.UUID
import kotlinx.coroutines.withTimeoutOrNull

/** What reading or writing a characteristic without pairing gave. */
enum class GattAccess {
    /** Done without pairing. */
    Open,
    /** Refused until the device is paired (insufficient authentication, encryption, authorisation or key size). */
    Protected,
    /** Refused for another reason, or no answer. */
    Failed,
    /** Not tried: not offered, or left alone on purpose (a control point, a firmware update). */
    NotTried,
}

/** One characteristic as the audit found it. */
data class GattChar(
    val service: UUID,
    val uuid: UUID,
    val properties: Int,
    val read: GattAccess = GattAccess.NotTried,
    val value: ByteArray? = null,
    /** Whether rewriting the value just read was accepted; [GattAccess.NotTried] when it was not attempted. */
    val write: GattAccess = GattAccess.NotTried,
) {
    val readable get() = properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
    val writable get() = properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
    val notifies get() = properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
    val short16: Int? get() = GattNames.uuid16(uuid)

    override fun equals(other: Any?) = other is GattChar && other.service == service && other.uuid == uuid && other.properties == properties &&
        other.read == read && other.write == write && (other.value?.contentEquals(value) ?: (value == null))
    override fun hashCode() = 31 * uuid.hashCode() + properties
}

/** The Device Information service's answers, and the Generic Access name. */
data class GattDeviceInfo(
    val name: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val serial: String? = null,
    val firmware: String? = null,
    val hardware: String? = null,
    val software: String? = null,
    /** PnP ID: the Bluetooth SIG (or USB) vendor, product and version. */
    val pnpVendor: Int? = null,
    val pnpProduct: Int? = null,
    val pnpVersion: Int? = null,
)

/** Everything one device's audit found. [error] is set when the connection did not go through. */
data class BleAuditReport(
    val address: String,
    val title: String,
    val rssi: Int?,
    val addressKind: BleAddrKind,
    /** The maker of a public address, from its prefix. */
    val ouiVendor: String?,
    /** Bluetooth SIG company id of the advertisement's manufacturer data. */
    val companyId: Int?,
    val connected: Boolean,
    val error: String? = null,
    val services: List<UUID> = emptyList(),
    val chars: List<GattChar> = emptyList(),
    val info: GattDeviceInfo = GattDeviceInfo(),
    /** Advertised readings anyone can pick up without connecting (thermometers, scales). */
    val broadcastsReadings: Boolean = false,
    val bonded: Boolean = false,
    val timeMs: Long = 0,
) {
    val products: List<Product> get() = listOfNotNull(FirmwareCpe.from(info.manufacturer, info.model))
    val findings: List<SecCheck> get() = BleAudit.findings(this)
    val worst: CheckLevel get() = findings.filter { it.level != CheckLevel.Good }.minOfOrNull { it.level.ordinal }?.let { CheckLevel.entries[it] } ?: CheckLevel.Good
}

/**
 * Bluetooth LE devices audit: what a stranger in range can read, change or update on a device without pairing it,
 * the chips with published flaws, and whether its address lets it be followed. It connects, lists the services, reads
 * what is readable, and tests writing by sending back the very value just read, so nothing changes; control points,
 * alerts and firmware updates are never written to.
 */
object BleAudit {
    private fun u(s: String): UUID = UUID.fromString(s)

    /** Firmware update services: an unsigned update would let anyone in range install other code. */
    val UpdateServices: Map<UUID, String> = mapOf(
        GattNames.uuid(0xFE59) to "Nordic DFU",
        u("00001530-1212-efde-1523-785feabcd123") to "Nordic DFU (legacy)",
        u("f000ffc0-0451-4000-b000-000000000000") to "TI OAD",
        u("1d14d6ee-fd63-4fa1-bfa4-8f47b42119f0") to "Silicon Labs OTA",
        u("00010203-0405-0607-0809-0a0b0c0d1912") to "Telink OTA",
        u("0000d0ff-3c17-d293-8e48-14fe2e4da212") to "Realtek OTA",
        u("0000fef5-0000-1000-8000-00805f9b34fb") to "Dialog SUOTA",
        u("8d53dc1d-1db7-4cd3-868b-8a527460aa84") to "Mcumgr SMP",
    )

    /** Serial bridges: whatever the device takes as commands goes through them. */
    val SerialServices: Map<UUID, String> = mapOf(
        GattNames.uuid(0xFFE0) to "HM-10 / HC-08 UART",
        u("6e400001-b5a3-f393-e0a9-e50e24dcca9e") to "Nordic UART",
        u("49535343-fe7d-4aa5-8fa9-9fafd205e455") to "Microchip transparent UART",
        u("0000fff0-0000-1000-8000-00805f9b34fb") to "UART 0xFFF0",
    )

    /** Health and body data services: what they hold is personal. */
    val HealthServices: Map<Int, Int> = mapOf(
        0x180D to R.string.heart_rate, 0x1810 to R.string.blood_pressure, 0x1822 to R.string.pulse_oximeter,
        0x181D to R.string.weight_scale, 0x181C to R.string.user_data, 0x1808 to R.string.bta_glucose,
        0x1809 to R.string.temperature, 0x181B to R.string.bta_body_composition,
    )

    /** Characteristics never written to, even with their own value: writing them starts something. */
    private val NeverWrite = setOf(
        0x2A06, 0x2A39, 0x2A4C, 0x2A52, 0x2A55, 0x2A66, 0x2A9F, 0x2AD9, 0x2BC6, 0x2B2B, 0x2A8A, 0x2A9E, 0x2AC6, 0x2B1F,
    )

    /** Chips whose Bluetooth LE stacks had published flaws (SweynTooth, 2020): their CVEs, by maker. */
    data class ChipFlaw(val maker: String, val cves: List<String>, val crypto: Boolean)

    private val ChipFlaws = listOf(
        listOf("texas instruments") to ChipFlaw("Texas Instruments", listOf("CVE-2019-17520", "CVE-2019-19193"), false),
        listOf("dialog") to ChipFlaw("Dialog Semiconductor", listOf("CVE-2019-17517", "CVE-2019-17518"), false),
        listOf("telink") to ChipFlaw("Telink", listOf("CVE-2019-19194"), true),
        listOf("cypress", "infineon") to ChipFlaw("Cypress / Infineon", listOf("CVE-2019-16336", "CVE-2019-17061"), false),
        listOf("nxp", "freescale") to ChipFlaw("NXP", listOf("CVE-2019-17060"), false),
        listOf("microchip", "atmel") to ChipFlaw("Microchip", listOf("CVE-2019-19195", "CVE-2019-19196"), true),
        listOf("stmicroelectronics", "st microelectronics") to ChipFlaw("STMicroelectronics", listOf("CVE-2019-19192"), false),
    )

    /** Bluetooth SIG company ids of the same chip makers. */
    private val ChipCompanies = mapOf(
        0x000D to "texas instruments", 0x00D2 to "dialog", 0x0211 to "telink", 0x0131 to "cypress", 0x0025 to "nxp",
        0x00CD to "microchip", 0x0030 to "stmicroelectronics",
    )

    /** The chip maker named by the device itself (Device Information, PnP ID), its address or its advertisement. */
    fun chipFlaw(r: BleAuditReport): ChipFlaw? {
        val names = listOfNotNull(r.info.manufacturer, r.ouiVendor, r.companyId?.let { ChipCompanies[it] }, r.info.pnpVendor?.let { ChipCompanies[it] })
            .map { it.lowercase() }
        return ChipFlaws.firstOrNull { (keys, _) -> names.any { n -> keys.any { it in n } } }?.second
    }

    private fun Int?.isIn(s: Set<Int>) = this != null && this in s

    private fun isUpdate(c: GattChar) = c.service in UpdateServices
    private fun isSerial(c: GattChar) = c.service in SerialServices

    /** Whether rewriting this characteristic's own value is safe to try. */
    fun mayRewrite(c: GattChar): Boolean =
        c.readable && c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 && c.read == GattAccess.Open &&
            (c.value?.size ?: 99) in 1..20 && !c.short16.isIn(NeverWrite) && !isUpdate(c) && GattNames.uuid16(c.service) != 0x1812

    fun findings(r: BleAuditReport): List<SecCheck> = buildList {
        val fixPair = S(R.string.bta_fix_pairing)
        // The address: fixed ones let the device be followed from day to day.
        when (r.addressKind) {
            BleAddrKind.Public -> add(SecCheck(CheckLevel.Warn, S(R.string.bta_addr_public_title), S(R.string.bta_addr_public_detail, r.ouiVendor ?: "—"), S(R.string.bta_addr_fix)))
            BleAddrKind.Static -> add(SecCheck(CheckLevel.Warn, S(R.string.bta_addr_static_title), S(R.string.bta_addr_static_detail), S(R.string.bta_addr_fix)))
            BleAddrKind.Resolvable -> add(SecCheck(CheckLevel.Good, S(R.string.bta_addr_private_title), S(R.string.bta_addr_private_detail)))
            else -> Unit
        }
        if (r.broadcastsReadings) add(SecCheck(CheckLevel.Info, S(R.string.bta_readings_title), S(R.string.bta_readings_detail), S(R.string.bta_readings_fix)))
        chipFlaw(r)?.let { f ->
            add(
                SecCheck(
                    CheckLevel.Warn, S(R.string.bta_chip_title, f.maker),
                    S(if (f.crypto) R.string.bta_chip_crypto_detail else R.string.bta_chip_detail, f.cves.joinToString(", ")) + " " + S(R.string.bta_to_check),
                    S(R.string.bta_chip_fix),
                ),
            )
        }
        if (!r.connected) {
            add(SecCheck(CheckLevel.Info, S(R.string.bta_no_connect_title), r.error ?: S(R.string.bta_no_connect_detail)))
            return@buildList
        }
        val chars = r.chars
        // Firmware update and serial bridges: offered to anyone who connects.
        r.services.filter { it in UpdateServices }.distinct().forEach { s ->
            val open = chars.any { it.service == s && (it.read == GattAccess.Open || it.write == GattAccess.Open) }
            add(
                SecCheck(
                    if (open) CheckLevel.Bad else CheckLevel.Warn, S(R.string.bta_dfu_title, UpdateServices.getValue(s)),
                    S(R.string.bta_dfu_detail) + " " + S(if (open) R.string.bta_confirmed else R.string.bta_to_check), S(R.string.bta_dfu_fix),
                ),
            )
        }
        r.services.filter { it in SerialServices }.distinct().forEach { s ->
            val protected = chars.any { it.service == s && (it.read == GattAccess.Protected || it.write == GattAccess.Protected) }
            if (!protected) add(SecCheck(CheckLevel.Warn, S(R.string.bta_serial_title, SerialServices.getValue(s)), S(R.string.bta_serial_detail) + " " + S(R.string.bta_to_check), fixPair))
        }
        // Writes accepted without pairing (the value just read, written back unchanged).
        val written = chars.filter { it.write == GattAccess.Open }
        written.filter { it.short16 == 0x2A00 }.forEach { _ ->
            add(SecCheck(CheckLevel.Warn, S(R.string.bta_name_write_title), S(R.string.bta_name_write_detail) + " " + S(R.string.bta_confirmed), fixPair))
        }
        val commands = written.filter { it.short16 == null || GattNames.uuid16(it.service) == null }
        if (commands.isNotEmpty()) {
            add(
                SecCheck(
                    CheckLevel.Bad, P(R.plurals.p_bta_open_writes, commands.size, commands.size),
                    S(R.string.bta_open_writes_detail, commands.joinToString(", ") { GattNames.short(it.uuid) }) + " " + S(R.string.bta_confirmed), fixPair,
                ),
            )
        }
        val untested = chars.filter { it.writable && it.write == GattAccess.NotTried && !isUpdate(it) && !isSerial(it) && !it.short16.isIn(NeverWrite) && (it.short16 == null || GattNames.uuid16(it.service) == null) }
        if (untested.isNotEmpty() && chars.none { it.read == GattAccess.Protected || it.write == GattAccess.Protected }) {
            add(SecCheck(CheckLevel.Warn, P(R.plurals.p_bta_untested_writes, untested.size, untested.size), S(R.string.bta_untested_writes_detail) + " " + S(R.string.bta_to_check), fixPair))
        }
        if (chars.any { it.read == GattAccess.Protected || it.write == GattAccess.Protected }) {
            add(SecCheck(CheckLevel.Good, S(R.string.bta_protected_title), S(R.string.bta_protected_detail)))
        }
        // Personal and health data read without pairing.
        val health = chars.filter { c -> GattNames.uuid16(c.service).isIn(HealthServices.keys) && c.read == GattAccess.Open }
        health.map { GattNames.uuid16(it.service)!! }.distinct().forEach { s ->
            add(SecCheck(CheckLevel.Bad, S(R.string.bta_health_title, S(HealthServices.getValue(s))), S(R.string.bta_health_detail) + " " + S(R.string.bta_confirmed), fixPair))
        }
        val healthOffered = r.services.mapNotNull { GattNames.uuid16(it) }.filter { it in HealthServices && it !in health.map { c -> GattNames.uuid16(c.service) } }
        if (healthOffered.isNotEmpty() && chars.none { it.read == GattAccess.Protected }) {
            add(SecCheck(CheckLevel.Warn, S(R.string.bta_health_offered_title), S(R.string.bta_health_offered_detail, healthOffered.joinToString(", ") { S(HealthServices.getValue(it)) }) + " " + S(R.string.bta_to_check), fixPair))
        }
        chars.firstOrNull { it.short16 == 0x2A25 && it.read == GattAccess.Open }?.let {
            add(SecCheck(CheckLevel.Warn, S(R.string.bta_serial_number_title), S(R.string.bta_serial_number_detail, r.info.serial ?: "—"), S(R.string.bta_serial_number_fix)))
        }
        // Keyboards and mice must not answer before pairing.
        if (chars.any { GattNames.uuid16(it.service) == 0x1812 && it.read == GattAccess.Open && it.short16.isIn(setOf(0x2A4B, 0x2A4D)) }) {
            add(SecCheck(CheckLevel.Bad, S(R.string.bta_hid_title), S(R.string.bta_hid_detail) + " " + S(R.string.bta_confirmed), S(R.string.bta_hid_fix)))
        }
        if (chars.any { GattNames.uuid16(it.service) == 0x1802 && it.short16 == 0x2A06 }) {
            add(SecCheck(CheckLevel.Info, S(R.string.bta_alert_title), S(R.string.bta_alert_detail)))
        }
        val proprietaryRead = chars.count { it.read == GattAccess.Open && (it.short16 == null || GattNames.uuid16(it.service) == null) }
        if (proprietaryRead > 0) add(SecCheck(CheckLevel.Info, P(R.plurals.p_bta_proprietary_read, proprietaryRead, proprietaryRead), S(R.string.bta_proprietary_read_detail)))
        if (r.info.firmware != null || r.info.software != null) {
            add(SecCheck(CheckLevel.Info, S(R.string.bta_firmware_title), listOfNotNull(r.info.firmware, r.info.software).distinct().joinToString(" · ") + " — " + S(R.string.bta_firmware_detail), S(R.string.bta_firmware_fix)))
        }
    }.distinctBy { it.title }.sortedBy { it.level.ordinal }

    // ---- the connection -------------------------------------------------------------------------

    private fun authRefused(e: Throwable) = (e as? GattException)?.status.isIn(setOf(5, 8, 12, 15, 137))

    /**
     * Connects to [device], reads every readable characteristic (stopping at the first one that asks for pairing, so
     * Android does not keep proposing to pair), rewrites the values that can be, and reads the Device Information.
     */
    @SuppressLint("MissingPermission")
    suspend fun audit(context: Context, device: BleDevice, ouiVendor: String?, bonded: Boolean, now: Long = System.currentTimeMillis(), onStep: (String) -> Unit = {}): BleAuditReport {
        val base = BleAuditReport(
            address = device.address, title = device.title, rssi = device.rssi, addressKind = device.addressKind(ouiVendor != null),
            ouiVendor = ouiVendor, companyId = device.companyId, connected = false,
            broadcastsReadings = runCatching { BleSensors.parse(device.ads, device.name) != null }.getOrDefault(false), bonded = bonded, timeMs = now,
        )
        val client = GattClient(context, device.address)
        return try {
            withTimeoutOrNull(60_000) {
                onStep(S(R.string.bta_step_connect))
                client.connect(10_000)
                client.requestMtu()
                onStep(S(R.string.bta_step_services))
                val services = client.discover()
                val gattChars = services.flatMap { s -> s.characteristics.map { s.uuid to it } }.take(80)
                val out = mutableListOf<GattChar>()
                var refused = false
                var writes = 0
                onStep(S(R.string.bta_step_read))
                for ((s, c) in gattChars) {
                    var g = GattChar(s, c.uuid, c.properties)
                    if (g.readable && !refused && !isUpdate(g)) {
                        g = runCatching { g.copy(read = GattAccess.Open, value = client.read(c)) }.getOrElse { e ->
                            if (authRefused(e)) { refused = true; g.copy(read = GattAccess.Protected) } else g.copy(read = GattAccess.Failed)
                        }
                    }
                    if (mayRewrite(g) && writes < 12 && !refused) {
                        writes++
                        g = runCatching { client.write(c, g.value!!); g.copy(write = GattAccess.Open) }.getOrElse { e ->
                            if (authRefused(e)) { refused = true; g.copy(write = GattAccess.Protected) } else g.copy(write = GattAccess.Failed)
                        }
                    }
                    out += g
                }
                fun text(service: Int, char: Int) = out.firstOrNull { GattNames.uuid16(it.service) == service && it.short16 == char && it.read == GattAccess.Open }?.value?.let(BleIdentifier::text)
                val pnp = out.firstOrNull { it.short16 == 0x2A50 && it.read == GattAccess.Open }?.value?.takeIf { it.size >= 7 }
                base.copy(
                    connected = true, services = services.map { it.uuid }, chars = out,
                    info = GattDeviceInfo(
                        name = text(0x1800, 0x2A00), manufacturer = text(0x180A, 0x2A29), model = text(0x180A, 0x2A24), serial = text(0x180A, 0x2A25),
                        firmware = text(0x180A, 0x2A26), hardware = text(0x180A, 0x2A27), software = text(0x180A, 0x2A28),
                        pnpVendor = pnp?.u16le(1), pnpProduct = pnp?.u16le(3), pnpVersion = pnp?.u16le(5),
                    ),
                )
            } ?: base.copy(error = S(R.string.bta_timeout))
        } catch (e: GattException) {
            base.copy(error = e.message)
        } catch (e: SecurityException) {
            base.copy(error = e.message)
        } finally {
            client.close()
        }
    }
}
