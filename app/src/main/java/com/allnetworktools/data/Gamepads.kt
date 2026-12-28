package com.allnetworktools.data

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allnetworktools.data.sdr.PadButton
import com.allnetworktools.data.sdr.PadState
import kotlin.math.abs

/** Who makes the console a controller is for: it decides the signs on its buttons and where the sticks are. */
enum class PadFamily { PlayStation, Xbox, Nintendo, Other }

/** A controller connected to the phone, with what is held down on it now. */
data class PhonePad(val id: Int, val name: String, val model: String?, val family: PadFamily, val batteryPercent: Int?, val state: PadState = PadState())

/** What tells one make of controller from another: USB and Bluetooth ids, names. */
object PadModels {
    private const val SONY = 0x054C
    private const val MICROSOFT = 0x045E
    private const val NINTENDO = 0x057E

    private val models = mapOf(
        SONY to mapOf(
            0x0268 to "DualShock 3 (PS3)", 0x05C4 to "DualShock 4 (PS4)", 0x09CC to "DualShock 4 (PS4)", 0x0BA0 to "DualShock 4 (PS4)",
            0x0CE6 to "DualSense (PS5)", 0x0DF2 to "DualSense Edge (PS5)",
        ),
        MICROSOFT to mapOf(
            0x028E to "Xbox 360", 0x028F to "Xbox 360", 0x0719 to "Xbox 360", 0x0291 to "Xbox 360", 0x02A1 to "Xbox 360",
            0x02D1 to "Xbox One", 0x02DD to "Xbox One", 0x02E3 to "Xbox One Elite", 0x02EA to "Xbox One S", 0x02E0 to "Xbox One S", 0x02FD to "Xbox One S",
            0x0B20 to "Xbox One S", 0x0B00 to "Xbox Elite 2", 0x0B05 to "Xbox Elite 2", 0x0B22 to "Xbox Elite 2", 0x0B12 to "Xbox Series X|S", 0x0B13 to "Xbox Series X|S",
        ),
        NINTENDO to mapOf(0x2006 to "Joy-Con (L)", 0x2007 to "Joy-Con (R)", 0x2009 to "Switch Pro"),
    )

    fun model(vendor: Int, product: Int): String? = models[vendor]?.get(product)

    fun family(vendor: Int, name: String?): PadFamily = when (vendor) {
        SONY -> PadFamily.PlayStation
        MICROSOFT -> PadFamily.Xbox
        NINTENDO -> PadFamily.Nintendo
        else -> named(name) ?: PadFamily.Other
    }

    /** The family of a controller known by its Bluetooth [name] only; null when the name is not that of one. */
    fun named(name: String?): PadFamily? {
        val n = name?.lowercase() ?: return null
        return when {
            // What a DualShock 3 or 4, then a DualSense, call themselves; a DualShock 4 is only "Wireless Controller".
            "dualsense" in n || "dualshock" in n || n.startsWith("playstation") || n == "wireless controller" -> PadFamily.PlayStation
            "xbox" in n && ("controller" in n || "gamepad" in n) -> PadFamily.Xbox
            n.startsWith("joy-con") || n == "pro controller" -> PadFamily.Nintendo
            "gamepad" in n || "game controller" in n -> PadFamily.Other
            else -> null
        }
    }

    /** By the maker of its Bluetooth address, as the public list names it. */
    fun ofMaker(vendor: String?): PadFamily {
        val v = vendor?.lowercase() ?: return PadFamily.Other
        return when {
            v.startsWith("sony") -> PadFamily.PlayStation
            v.startsWith("microsoft") -> PadFamily.Xbox
            v.startsWith("nintendo") -> PadFamily.Nintendo
            else -> PadFamily.Other
        }
    }
}

/**
 * The controllers connected to the phone, by Bluetooth or USB, while the page that shows them is open: the activity gives
 * its events here first, so that a press shows on screen instead of moving about the app. The phone's own keys are
 * left alone. On the main thread only.
 */
object Gamepads {
    var watching = false
        private set
    var pads by mutableStateOf<List<PhonePad>>(emptyList())
        private set

    fun watch(on: Boolean) {
        watching = on
        if (on) refresh() else pads = emptyList()
    }

    /** Reads the list of controllers again: one came or went, or its battery changed. */
    fun refresh() {
        if (!watching) return
        forTest?.let { pads = it; return }
        val old = pads.associateBy { it.id }
        pads = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.filter(::isPad).map { describe(it, old[it.id]?.state ?: PadState()) }
    }

    /** The controllers a test connects. */
    internal var forTest: List<PhonePad>? = null

    private fun describe(d: InputDevice, state: PadState): PhonePad {
        val battery = runCatching { d.batteryState.takeIf { it.isPresent }?.capacity?.takeIf { !it.isNaN() && it in 0f..1f } }.getOrNull()
        return PhonePad(d.id, d.name, PadModels.model(d.vendorId, d.productId), PadModels.family(d.vendorId, d.name), battery?.let { (it * 100).toInt() }, state)
    }

    private fun isPad(d: InputDevice): Boolean =
        !d.isVirtual && (d.supportsSource(InputDevice.SOURCE_GAMEPAD) || d.supportsSource(InputDevice.SOURCE_JOYSTICK)) && d.hasKeys(KeyEvent.KEYCODE_BUTTON_A)[0]

    private fun change(d: InputDevice?, id: Int, f: (PadState) -> PadState) {
        val list = if (pads.any { it.id == id }) pads else pads + describe(d ?: return, PadState())
        pads = list.map { if (it.id == id) it.copy(state = f(it.state)) else it }
    }

    /** True when the event is a controller's button, taken. */
    fun key(e: KeyEvent): Boolean {
        if (!watching || !(e.isFromSource(InputDevice.SOURCE_GAMEPAD) || e.isFromSource(InputDevice.SOURCE_JOYSTICK) || pads.any { it.id == e.deviceId })) return false
        val b = button(e.keyCode) ?: return false
        change(e.device, e.deviceId) { s ->
            val on = if (e.action == KeyEvent.ACTION_DOWN) s.buttons + b else s.buttons - b
            // A trigger that is only a button is either up or fully pressed; one with a course tells by its axis.
            val full = if (b in on) 1f else 0f
            when {
                b == PadButton.L2 && !analog(e.device, LEFT) -> s.copy(buttons = on, leftTrigger = full)
                b == PadButton.R2 && !analog(e.device, RIGHT) -> s.copy(buttons = on, rightTrigger = full)
                else -> s.copy(buttons = on)
            }
        }
        return true
    }

    /** True when the event is a controller's sticks, triggers or cross, taken. */
    fun motion(e: MotionEvent): Boolean {
        if (!watching || !e.isFromSource(InputDevice.SOURCE_JOYSTICK) || e.action != MotionEvent.ACTION_MOVE) return false
        val d = e.device
        change(d, e.deviceId) { moved(it, { axis -> e.getAxisValue(axis) }, { axis -> d?.getMotionRange(axis, e.source)?.flat ?: 0f }, analog(d, LEFT), analog(d, RIGHT)) }
        return true
    }

    private val LEFT = intArrayOf(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE)
    private val RIGHT = intArrayOf(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS)

    private fun analog(d: InputDevice?, axes: IntArray) = d != null && axes.any { d.getMotionRange(it) != null }

    /** [s] with the sticks and triggers as [axis] gives them; what is within its rest zone ([flat]) counts as still. */
    internal fun moved(s: PadState, axis: (Int) -> Float, flat: (Int) -> Float, left: Boolean, right: Boolean): PadState {
        fun stick(a: Int): Float { val v = axis(a); return if (abs(v) <= maxOf(flat(a), 0.04f)) 0f else v.coerceIn(-1f, 1f) }
        val hx = axis(MotionEvent.AXIS_HAT_X)
        val hy = axis(MotionEvent.AXIS_HAT_Y)
        val lt = LEFT.maxOf(axis).coerceIn(0f, 1f)
        val rt = RIGHT.maxOf(axis).coerceIn(0f, 1f)
        val on = s.buttons.toMutableSet()
        fun set(b: PadButton, v: Boolean) { if (v) on += b else on -= b }
        // Of the two ways a cross is reported, this one: the other comes as keys.
        if (hx != 0f || hy != 0f || s.hat) {
            set(PadButton.Left, hx < -0.5f); set(PadButton.Right, hx > 0.5f); set(PadButton.Up, hy < -0.5f); set(PadButton.Down, hy > 0.5f)
        }
        if (left) set(PadButton.L2, lt > 0.1f)
        if (right) set(PadButton.R2, rt > 0.1f)
        return s.copy(
            buttons = on, leftX = stick(MotionEvent.AXIS_X), leftY = stick(MotionEvent.AXIS_Y), rightX = stick(MotionEvent.AXIS_Z), rightY = stick(MotionEvent.AXIS_RZ),
            leftTrigger = if (left) lt else s.leftTrigger, rightTrigger = if (right) rt else s.rightTrigger, hat = hx != 0f || hy != 0f,
        )
    }

    /** Android names the four front buttons by their place, as on an Xbox controller, whatever sign they bear. */
    internal fun button(code: Int): PadButton? = when (code) {
        KeyEvent.KEYCODE_BUTTON_A -> PadButton.South
        KeyEvent.KEYCODE_BUTTON_B -> PadButton.East
        KeyEvent.KEYCODE_BUTTON_X -> PadButton.West
        KeyEvent.KEYCODE_BUTTON_Y -> PadButton.North
        KeyEvent.KEYCODE_BUTTON_L1 -> PadButton.L1
        KeyEvent.KEYCODE_BUTTON_R1 -> PadButton.R1
        KeyEvent.KEYCODE_BUTTON_L2 -> PadButton.L2
        KeyEvent.KEYCODE_BUTTON_R2 -> PadButton.R2
        KeyEvent.KEYCODE_BUTTON_THUMBL -> PadButton.L3
        KeyEvent.KEYCODE_BUTTON_THUMBR -> PadButton.R3
        KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> PadButton.Start
        // Some Xbox controllers send their View button as a Back key.
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BACK -> PadButton.Select
        KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_HOME -> PadButton.Home
        KeyEvent.KEYCODE_MEDIA_RECORD -> PadButton.Share
        KeyEvent.KEYCODE_DPAD_UP -> PadButton.Up
        KeyEvent.KEYCODE_DPAD_DOWN -> PadButton.Down
        KeyEvent.KEYCODE_DPAD_LEFT -> PadButton.Left
        KeyEvent.KEYCODE_DPAD_RIGHT -> PadButton.Right
        else -> null
    }
}
