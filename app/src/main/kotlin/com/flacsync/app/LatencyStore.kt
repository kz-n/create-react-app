package com.flacsync.app

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/**
 * Per-output-device audio latency compensation, remembered across sessions.
 *
 * Android cannot measure Bluetooth A2DP latency (codec + link buffering,
 * typically 150-300ms), so we start from a sensible default per device type
 * and let the user fine-tune by ear with a slider. The chosen value is stored
 * per device identity, so the Redmi Buds keep their setting independently of
 * wired IEMs or the speaker.
 */
class LatencyStore(context: Context) {

    private val prefs = context.getSharedPreferences("latency", Context.MODE_PRIVATE)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    data class Output(val key: String, val displayName: String, val isBluetooth: Boolean)

    /**
     * The device audio is currently routing to. A2DP always wins the audio
     * route when connected, then wired, then the built-in speaker.
     */
    fun currentOutput(): Output {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        if (bt != null) {
            val name = bt.productName?.toString().takeUnless { it.isNullOrBlank() } ?: "Bluetooth"
            return Output("bt:$name", name, isBluetooth = true)
        }
        val wired = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_DEVICE
        }
        if (wired != null) {
            return Output("wired", "Wired output", isBluetooth = false)
        }
        return Output("speaker", "Speaker", isBluetooth = false)
    }

    /** Saved (or default) latency for the given output, in milliseconds. */
    fun latencyMsFor(output: Output): Long {
        val default = if (output.isBluetooth) DEFAULT_BLUETOOTH_MS else 0L
        return prefs.getLong(output.key, default)
    }

    fun setLatencyMs(output: Output, latencyMs: Long) {
        prefs.edit().putLong(output.key, latencyMs.coerceIn(0, MAX_LATENCY_MS)).apply()
    }

    companion object {
        /** Typical A2DP (AAC/LDAC) end-to-end latency; starting point for the slider. */
        const val DEFAULT_BLUETOOTH_MS = 200L
        const val MAX_LATENCY_MS = 500L
    }
}
