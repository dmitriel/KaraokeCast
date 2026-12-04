package com.karaokecast.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log

/**
 * Bluetooth headsets expose their mic only through the "call" link (classic SCO or LE Audio).
 * This turns that link on while at least one Bluetooth mic is in use.
 */
object BluetoothCallAudio {
    private var users = 0

    /** Blocks (up to ~3 s) until the call link is up. Call from an audio thread, not the UI. */
    @Synchronized
    fun acquire(ctx: Context, mic: AudioDeviceInfo): Boolean {
        val am = ctx.getSystemService(AudioManager::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                val candidates = am.availableCommunicationDevices.filter {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                val target = candidates.firstOrNull { it.address == mic.address } ?: candidates.firstOrNull()
                    ?: return false
                if (am.communicationDevice?.id != target.id && !am.setCommunicationDevice(target)) return false
                val until = System.currentTimeMillis() + 3000
                while (am.communicationDevice?.id != target.id && System.currentTimeMillis() < until) Thread.sleep(50)
            } else {
                @Suppress("DEPRECATION")
                if (users == 0) {
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    Thread.sleep(1500) // SCO takes about a second to connect
                }
            }
            users++
            return true
        } catch (e: Exception) {
            Log.w("BluetoothCallAudio", "could not start Bluetooth mic link", e)
            return false
        }
    }

    @Synchronized
    fun release(ctx: Context) {
        if (users == 0) return
        if (--users > 0) return
        val am = ctx.getSystemService(AudioManager::class.java)
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            else @Suppress("DEPRECATION") { am.isBluetoothScoOn = false; am.stopBluetoothSco() }
        }
    }
}
