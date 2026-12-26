package me.kavishdevar.librepods.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.audio.virtualmic.VirtualMicPrefs
import me.kavishdevar.librepods.data.xposed.XposedRemotePrefProvider

object XposedState {
    const val VENDOR_ID_HOOK_KEY = "vendor_id_hook"

    var isAvailable: Boolean = false
    var bluetoothScopeEnabled: Boolean = false

    private val _vendorIdHook = MutableStateFlow(false)
    val vendorIdHookFlow: StateFlow<Boolean> = _vendorIdHook.asStateFlow()

    private val _virtualMic = MutableStateFlow(false)
    val virtualMicFlow: StateFlow<Boolean> = _virtualMic.asStateFlow()

    private val _virtualMicSpoofMode = MutableStateFlow(false)
    val virtualMicSpoofModeFlow: StateFlow<Boolean> = _virtualMicSpoofMode.asStateFlow()

    @Volatile
    private var initialized: Boolean = false

    val isVendorIdHookEnabled: Boolean
        get() {
            if (!initialized) refreshRemotePrefs()
            return _vendorIdHook.value
        }

    fun refreshRemotePrefs() {
        runCatching {
            val pref = XposedRemotePrefProvider.create()
            _vendorIdHook.value = pref.getBoolean(VENDOR_ID_HOOK_KEY, false)
            _virtualMic.value = pref.getBoolean(VirtualMicPrefs.KEY_ENABLED, false)
            _virtualMicSpoofMode.value = pref.getBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, false)
            initialized = true
        }
    }

    fun setVendorIdHook(enabled: Boolean) {
        runCatching {
            XposedRemotePrefProvider.create().putBoolean(VENDOR_ID_HOOK_KEY, enabled)
        }
        initialized = true
        _vendorIdHook.value = enabled
    }

    fun setVirtualMic(enabled: Boolean) {
        runCatching {
            XposedRemotePrefProvider.create().putBoolean(VirtualMicPrefs.KEY_ENABLED, enabled)
        }
        initialized = true
        _virtualMic.value = enabled
    }

    fun setVirtualMicSpoofMode(enabled: Boolean) {
        runCatching {
            XposedRemotePrefProvider.create().putBoolean(VirtualMicPrefs.KEY_SPOOF_CALL_MODE, enabled)
        }
        initialized = true
        _virtualMicSpoofMode.value = enabled
    }
}
