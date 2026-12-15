package cn.anran.aiassistant.direct.capture

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

internal object BluetoothMicPolicy {
    fun isBluetooth(key: String) = key.startsWith("bluetooth:")
    fun settleMillis(key: String) = if (isBluetooth(key)) 8000L else 2000L

    fun matchingSink(input: InputEndpoint, sinks: List<InputEndpoint>): Int? {
        val key = InputPolicy.key(input) ?: return null
        if (!isBluetooth(key)) return null
        val matching = sinks.filter { !it.source && it.type == input.type && InputPolicy.key(it.copy(source = true)) == key }
        return matching.singleOrNull()?.id
    }
}

/** One lease per AudioRecord. Never changes the phone's audio mode or chooses a speaker. */
@Suppress("DEPRECATION")
internal class BluetoothInputRoute(private val manager: AudioManager) {
    private var selected: String? = null
    @Volatile var waitingForRead = false
        private set
    @Volatile var stalled = false
        private set

    @Synchronized fun interruptStalledRead(): Boolean {
        if (selected == null || stalled) return false
        stalled = true
        return true
    }

    @Synchronized fun request(key: String, input: AudioDeviceInfo): Boolean {
        if (!BluetoothMicPolicy.isBluetooth(key)) {
            close()
            return true
        }
        if (callOccupiesInput(manager.mode)) return false
        if (key == selected) return true
        close()
        return runCatching {
            if (Build.VERSION.SDK_INT >= 31) {
                val sinks = manager.availableCommunicationDevices
                val id = BluetoothMicPolicy.matchingSink(AudioInputs.endpoint(input), sinks.map(AudioInputs::endpoint))
                val sink = sinks.singleOrNull { it.id == id } ?: return false
                if (!manager.setCommunicationDevice(sink)) return false
            } else {
                // Legacy SCO can open the current headset only; there is no endpoint argument.
                val candidates = AudioInputs.devices(manager).filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (candidates.size != 1 || candidates.single().id != input.id || !manager.isBluetoothScoAvailableOffCall) return false
                manager.startBluetoothSco()
            }
            selected = key
            waitingForRead = true
            true
        }.getOrDefault(false)
    }

    @Synchronized fun close() {
        if (selected == null) return
        selected = null
        waitingForRead = false
        stalled = false
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice() else manager.stopBluetoothSco()
        }
    }
}
