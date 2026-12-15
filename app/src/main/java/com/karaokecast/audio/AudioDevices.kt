package com.karaokecast.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioDeviceInfo.*
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** An input (mic) or output (speaker) the user can route to. [info] is null for "let Android choose". */
data class AudioDev(
    val key: String,
    val label: String,
    val type: Int,
    val info: AudioDeviceInfo?,
    val isInput: Boolean,
) {
    val isDefault get() = info == null
    val isBluetooth get() = type in BT_TYPES
    /** Bluetooth headset mics only work in "call mode" (HFP/SCO or LE Audio). */
    val needsCallMode get() = isInput && (type == TYPE_BLUETOOTH_SCO || type == TYPE_BLE_HEADSET)
    val isPhoneSpeaker get() = type == TYPE_BUILTIN_SPEAKER

    companion object {
        val BT_TYPES = setOf(TYPE_BLUETOOTH_A2DP, TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_BLE_BROADCAST)
    }
}

/** Live list of the phone's audio inputs and outputs, updated as devices are plugged in or paired. */
object AudioDevices {
    const val DEFAULT = "default"
    private const val TYPE_DEFAULT = -1

    private val defaultIn = AudioDev(DEFAULT, "Default mic (Android chooses)", TYPE_DEFAULT, null, true)
    private val defaultOut = AudioDev(DEFAULT, "Default output (Android chooses)", TYPE_DEFAULT, null, false)

    private val _inputs = MutableStateFlow(listOf(defaultIn))
    val inputs: StateFlow<List<AudioDev>> = _inputs.asStateFlow()
    private val _outputs = MutableStateFlow(listOf(defaultOut))
    val outputs: StateFlow<List<AudioDev>> = _outputs.asStateFlow()

    private lateinit var am: AudioManager

    /** Bumped whenever the device list changes; plans that use "Default" restart on it, since
     *  Android re-routes (and disconnects) default streams when a device comes or goes. */
    @Volatile var generation = 0
        private set

    private val INPUT_TYPES = setOf(
        TYPE_BUILTIN_MIC, TYPE_WIRED_HEADSET, TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_USB_ACCESSORY,
        TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET, TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL, TYPE_DOCK,
    )
    private val OUTPUT_TYPES = setOf(
        TYPE_BUILTIN_SPEAKER, TYPE_WIRED_HEADPHONES, TYPE_WIRED_HEADSET, TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL,
        TYPE_AUX_LINE, TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_USB_ACCESSORY, TYPE_BLUETOOTH_A2DP,
        TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER, TYPE_HDMI, TYPE_HDMI_ARC, TYPE_HDMI_EARC, TYPE_DOCK,
    )

    fun init(ctx: Context) {
        am = ctx.getSystemService(AudioManager::class.java)
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
        }, Handler(Looper.getMainLooper()))
        refresh()
    }

    fun refresh() {
        val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type in INPUT_TYPES }.map { it.toDev(true) }.distinctBy { it.key }
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in OUTPUT_TYPES }.map { it.toDev(false) }.distinctBy { it.key }
        com.karaokecast.data.Prefs.adoptLegacyKeys(ins.map { it.key to legacyKeyOf(it.info!!) }, outs.map { it.key to legacyKeyOf(it.info!!) })
        generation++
        _inputs.value = listOf(defaultIn) + ins
        _outputs.value = listOf(defaultOut) + outs
    }

    /**
     * Saved settings are keyed by this, so it must survive unplugging. USB and wired devices are
     * keyed by kind + name only: Android renumbers a USB adapter ("card=N") on every plug-in, and
     * may even report it as a different USB type.
     */
    fun keyOf(d: AudioDeviceInfo): String = when (d.type) {
        TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_USB_ACCESSORY -> "usb||${d.productName}"
        TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES -> "wired||" // one jack, whether or not a mic was detected
        else -> "${d.type}|${addressOf(d)}|${d.productName}"
    }

    /** Key format of v1.0, which included the (unstable) address. */
    private fun legacyKeyOf(d: AudioDeviceInfo) = "${d.type}|${addressOf(d)}|${d.productName}"

    private fun addressOf(d: AudioDeviceInfo): String = if (android.os.Build.VERSION.SDK_INT >= 28) d.address.orEmpty() else ""

    private fun AudioDeviceInfo.toDev(input: Boolean) = AudioDev(keyOf(this), labelOf(this, input), type, this, input)

    fun labelOf(d: AudioDeviceInfo, input: Boolean): String {
        val name = d.productName?.toString()?.trim().orEmpty()
        val addr = addressOf(d)
        return when (d.type) {
            TYPE_BUILTIN_MIC -> if (addr.isNotBlank() && !addr.contains(':')) "Phone mic ($addr)" else "Phone mic"
            TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            TYPE_WIRED_HEADSET -> if (input) "Wired headset mic" else "Wired headset"
            TYPE_WIRED_HEADPHONES -> "Wired headphones"
            TYPE_LINE_ANALOG, TYPE_AUX_LINE -> "Line ${if (input) "in" else "out"}"
            TYPE_LINE_DIGITAL -> "Digital line ${if (input) "in" else "out"}"
            TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_USB_ACCESSORY -> "USB: ${name.ifEmpty { "audio device" }}"
            TYPE_BLUETOOTH_A2DP -> "Bluetooth: ${name.ifEmpty { "speaker" }}"
            TYPE_BLUETOOTH_SCO -> "Bluetooth mic: ${name.ifEmpty { "headset" }} (call quality)"
            TYPE_BLE_HEADSET -> "Bluetooth LE: ${name.ifEmpty { "headset" }}${if (input) " (call mode)" else ""}"
            TYPE_BLE_SPEAKER -> "Bluetooth LE: ${name.ifEmpty { "speaker" }}"
            TYPE_HDMI, TYPE_HDMI_ARC, TYPE_HDMI_EARC -> "HDMI${if (name.isNotEmpty()) ": $name" else ""}"
            TYPE_DOCK -> "Dock"
            else -> name.ifEmpty { "Audio device" }
        }
    }
}
