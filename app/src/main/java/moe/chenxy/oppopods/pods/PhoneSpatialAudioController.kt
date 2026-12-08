package moe.chenxy.oppopods.pods

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.Spatializer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import moe.chenxy.oppopods.config.ConfigManager
import moe.chenxy.oppopods.hook.Log

/**
 * Drives Android's native phone-side [Spatializer] + Bluetooth Classic HID Head Tracker
 * from inside `com.android.bluetooth` (which holds MODIFY_DEFAULT_AUDIO_EFFECTS &
 * BLUETOOTH_PRIVILEGED), matching ColorOS's `PhoneSpatialAudioVM` architecture so
 * LHDC V5 (Hi-Res) and Spatial Audio (Fixed / Head Tracking) can run simultaneously
 * without overloading the earbuds' DSP.
 *
 * Includes a pure in-memory keep-alive listener (zero persistent system setting writes)
 * so external pages like HyperOS MiSound cannot silently turn off Spatializer while
 * the earbuds are actively using phone-side spatial audio.
 */
object PhoneSpatialAudioController {
    private const val TAG = "OppoPods-PhoneSpatial"
    private const val STATE_PREFS_NAME = "oppopods_phone_spatial_state"
    private const val HID_HOST_PROFILE = 4 // BluetoothProfile.HID_HOST
    private const val CONNECTION_POLICY_ALLOWED = 100 // BluetoothProfile.CONNECTION_POLICY_ALLOWED
    private const val ROLE_OUTPUT = 2 // AudioDeviceAttributes.ROLE_OUTPUT
    private const val HEAD_TRACKING_MODE_DISABLED = -1
    private const val HEAD_TRACKING_MODE_RELATIVE_WORLD = 1
    private const val RESTORE_DEBOUNCE_MS = 350L
    private const val RESTORE_WINDOW_MS = 10_000L
    private const val MAX_RESTORES_PER_WINDOW = 6

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioDeviceAttributesClass: Class<*>? by lazy {
        runCatching { Class.forName("android.media.AudioDeviceAttributes") }.getOrNull()
    }

    @Volatile
    private var activeContext: Context? = null
    @Volatile
    private var activeDevice: BluetoothDevice? = null
    @Volatile
    private var desiredMode: Int = ConfigManager.SPATIAL_AUDIO_OFF
    @Volatile
    private var applyingSelf: Boolean = false
    @Volatile
    private var stateListener: Spatializer.OnSpatializerStateChangedListener? = null
    @Volatile
    private var restoreWindowStartMs: Long = 0L
    @Volatile
    private var restoreCountInWindow: Int = 0

    private val restoreRunnable = Runnable {
        val ctx = activeContext ?: return@Runnable
        val dev = activeDevice ?: return@Runnable
        val mode = desiredMode
        if (mode == ConfigManager.SPATIAL_AUDIO_OFF) return@Runnable
        if (activeDevice == null) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (now - restoreWindowStartMs > RESTORE_WINDOW_MS) {
            restoreWindowStartMs = now
            restoreCountInWindow = 0
        }
        if (restoreCountInWindow >= MAX_RESTORES_PER_WINDOW) {
            Log.w(TAG, "keep-alive restore throttled ($restoreCountInWindow in ${RESTORE_WINDOW_MS}ms)")
            return@Runnable
        }
        restoreCountInWindow++
        Log.i(TAG, "keep-alive restoring phone Spatializer mode=$mode addr=${dev.address} (#$restoreCountInWindow)")
        RfcommLog.i(ctx, TAG, "Keep-alive restoring phone Spatializer mode=$mode")
        applyMode(ctx, dev, mode, persist = false)
    }

    fun getSavedMode(context: Context, address: String): Int = runCatching {
        val prefs = (context.applicationContext ?: context)
            .getSharedPreferences(STATE_PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getInt("mode_${address.uppercase()}", ConfigManager.SPATIAL_AUDIO_OFF)
            .coerceIn(ConfigManager.SPATIAL_AUDIO_OFF, ConfigManager.SPATIAL_AUDIO_HEAD_TRACKING)
    }.getOrDefault(ConfigManager.SPATIAL_AUDIO_OFF)

    private fun saveMode(context: Context, address: String, mode: Int) {
        runCatching {
            val normalized = mode.coerceIn(ConfigManager.SPATIAL_AUDIO_OFF, ConfigManager.SPATIAL_AUDIO_HEAD_TRACKING)
            val prefs = (context.applicationContext ?: context)
                .getSharedPreferences(STATE_PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putInt("mode_${address.uppercase()}", normalized)
                .apply()
            Log.i(TAG, "Saved phone spatial audio mode=$normalized addr=$address")
        }.onFailure {
            Log.w(TAG, "saveMode failed for $address", it)
        }
    }

    fun isAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return runCatching {
            val am = context.getSystemService(AudioManager::class.java) ?: return false
            am.spatializer.isAvailable
        }.getOrDefault(false)
    }

    fun isActiveForPhone(): Boolean = desiredMode != ConfigManager.SPATIAL_AUDIO_OFF && activeDevice != null

    fun getCurrentMode(context: Context, address: String): Int {
        if (!isAvailable(context)) return ConfigManager.SPATIAL_AUDIO_OFF
        if (desiredMode != ConfigManager.SPATIAL_AUDIO_OFF &&
            activeDevice?.address.equals(address, ignoreCase = true)
        ) {
            return desiredMode
        }
        return runCatching {
            val am = context.getSystemService(AudioManager::class.java) ?: return ConfigManager.SPATIAL_AUDIO_OFF
            val sp = am.spatializer
            if (!sp.isEnabled) return ConfigManager.SPATIAL_AUDIO_OFF
            val attrsCls = audioDeviceAttributesClass ?: return ConfigManager.SPATIAL_AUDIO_FIXED
            val attrs = a2dpAttributes(address) ?: return ConfigManager.SPATIAL_AUDIO_FIXED
            val htEnabled = invokeBoolean(sp, "isHeadTrackerEnabled", arrayOf(attrsCls), attrs)
            val desired = invokeInt(sp, "getDesiredHeadTrackingMode", emptyArray())
            if (htEnabled == true || desired == HEAD_TRACKING_MODE_RELATIVE_WORLD) {
                ConfigManager.SPATIAL_AUDIO_HEAD_TRACKING
            } else {
                ConfigManager.SPATIAL_AUDIO_FIXED
            }
        }.getOrDefault(ConfigManager.SPATIAL_AUDIO_OFF)
    }

    fun applyMode(context: Context, device: BluetoothDevice, mode: Int, persist: Boolean = true): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (persist) {
            saveMode(context, device.address, mode)
        }
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val sp = am.spatializer
        if (!sp.isAvailable) {
            Log.w(TAG, "applyMode($mode) skipped: Spatializer not available")
            RfcommLog.w(context, TAG, "Phone Spatializer not available on this device")
            return false
        }

        val attrsCls = audioDeviceAttributesClass ?: run {
            Log.e(TAG, "AudioDeviceAttributes class not found")
            return false
        }
        val attrs = a2dpAttributes(device.address) ?: run {
            Log.e(TAG, "Failed to construct AudioDeviceAttributes for ${device.address}")
            return false
        }

        mainHandler.removeCallbacks(restoreRunnable)
        desiredMode = mode
        if (mode == ConfigManager.SPATIAL_AUDIO_OFF) {
            unregisterKeepAlive(sp)
            activeDevice = null
        } else {
            activeContext = context.applicationContext ?: context
            activeDevice = device
            registerKeepAlive(sp)
        }

        applyingSelf = true
        val ok = try {
            runCatching {
                when (mode) {
                    ConfigManager.SPATIAL_AUDIO_OFF -> {
                        invokeVoid(sp, "setHeadTrackerEnabled", arrayOf(Boolean::class.javaPrimitiveType!!, attrsCls), false, attrs)
                        invokeVoid(sp, "setDesiredHeadTrackingMode", arrayOf(Int::class.javaPrimitiveType!!), HEAD_TRACKING_MODE_DISABLED)
                        invokeVoid(sp, "setEnabled", arrayOf(Boolean::class.javaPrimitiveType!!), false)
                    }
                    ConfigManager.SPATIAL_AUDIO_FIXED -> {
                        ensureCompatibleDevice(sp, attrsCls, attrs)
                        invokeVoid(sp, "setEnabled", arrayOf(Boolean::class.javaPrimitiveType!!), true)
                        invokeVoid(sp, "setHeadTrackerEnabled", arrayOf(Boolean::class.javaPrimitiveType!!, attrsCls), false, attrs)
                        invokeVoid(sp, "setDesiredHeadTrackingMode", arrayOf(Int::class.javaPrimitiveType!!), HEAD_TRACKING_MODE_DISABLED)
                    }
                    ConfigManager.SPATIAL_AUDIO_HEAD_TRACKING -> {
                        ensureCompatibleDevice(sp, attrsCls, attrs)
                        invokeVoid(sp, "setEnabled", arrayOf(Boolean::class.javaPrimitiveType!!), true)
                        invokeVoid(sp, "setHeadTrackerEnabled", arrayOf(Boolean::class.javaPrimitiveType!!, attrsCls), true, attrs)
                        invokeVoid(sp, "setDesiredHeadTrackingMode", arrayOf(Int::class.javaPrimitiveType!!), HEAD_TRACKING_MODE_RELATIVE_WORLD)
                        if (!sp.isHeadTrackerAvailable) {
                            mainHandler.postDelayed({
                                if (desiredMode == ConfigManager.SPATIAL_AUDIO_HEAD_TRACKING && !sp.isHeadTrackerAvailable) {
                                    connectHidHeadTracker(context, device)
                                }
                            }, 600L)
                        }
                    }
                }
                true
            }.onFailure {
                Log.e(TAG, "applyMode($mode) failed", it)
                RfcommLog.e(context, TAG, "Phone Spatializer applyMode($mode) failed: ${it.message}")
            }.getOrDefault(false)
        } finally {
            mainHandler.postDelayed({ applyingSelf = false }, 150L)
        }

        val enabledNow = runCatching { sp.isEnabled }.getOrDefault(false)
        val htAvail = runCatching { sp.isHeadTrackerAvailable }.getOrDefault(false)
        val htMode = invokeInt(sp, "getHeadTrackingMode", emptyArray())
        val msg = "applyMode($mode) ok=$ok enabled=$enabledNow htAvail=$htAvail htMode=$htMode addr=${device.address}"
        Log.i(TAG, msg)
        RfcommLog.i(context, TAG, msg)
        return ok
    }

    fun onDeviceDisconnected() {
        mainHandler.removeCallbacks(restoreRunnable)
        val ctx = activeContext
        val dev = activeDevice
        val wasActive = desiredMode != ConfigManager.SPATIAL_AUDIO_OFF
        desiredMode = ConfigManager.SPATIAL_AUDIO_OFF
        activeDevice = null
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val sp = ctx.getSystemService(AudioManager::class.java)?.spatializer ?: return@runCatching
                unregisterKeepAlive(sp)
                if (wasActive && dev != null) {
                    // Cleanly turn off Spatializer via BLUETOOTH_UID without erasing saved preference
                    applyingSelf = true
                    try {
                        invokeVoid(sp, "setEnabled", arrayOf(Boolean::class.javaPrimitiveType!!), false)
                    } finally {
                        mainHandler.postDelayed({ applyingSelf = false }, 150L)
                    }
                }
            }
        }
    }

    private fun registerKeepAlive(sp: Spatializer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (stateListener != null) return
        val listener = object : Spatializer.OnSpatializerStateChangedListener {
            override fun onSpatializerEnabledChanged(spatializer: Spatializer, enabled: Boolean) {
                if (applyingSelf || enabled || desiredMode == ConfigManager.SPATIAL_AUDIO_OFF) return
                val dev = activeDevice ?: return
                if (activeDevice == null) return
                Log.i(TAG, "Spatializer externally disabled while active (desired=$desiredMode), scheduling restore")
                mainHandler.removeCallbacks(restoreRunnable)
                mainHandler.postDelayed(restoreRunnable, RESTORE_DEBOUNCE_MS)
            }

            override fun onSpatializerAvailableChanged(spatializer: Spatializer, available: Boolean) = Unit
        }
        runCatching {
            sp.addOnSpatializerStateChangedListener({ r -> mainHandler.post(r) }, listener)
            stateListener = listener
        }.onFailure {
            Log.w(TAG, "registerKeepAlive failed", it)
        }
    }

    private fun unregisterKeepAlive(sp: Spatializer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val listener = stateListener ?: return
        stateListener = null
        runCatching { sp.removeOnSpatializerStateChangedListener(listener) }
    }

    private fun ensureCompatibleDevice(sp: Spatializer, attrsCls: Class<*>, attrs: Any) {
        val existing = runCatching {
            val m = sp.javaClass.getMethod("getCompatibleAudioDevices")
            m.invoke(sp) as? List<*>
        }.getOrNull()
        val alreadyAdded = existing?.any { it == attrs } == true
        if (!alreadyAdded) {
            invokeVoid(sp, "addCompatibleAudioDevice", arrayOf(attrsCls), attrs)
        }
    }

    /**
     * Connects Classic Bluetooth HID_HOST to the earbuds so Android's SensorService
     * registers the standard Bluetooth HID Head Tracker dynamic sensor.
     */
    fun connectHidHeadTracker(context: Context, device: BluetoothDevice) {
        val directResult = runCatching {
            val cls = Class.forName("com.android.bluetooth.hid.HidHostService", false, context.classLoader)
            val svc = cls.getMethod("getHidHostService").invoke(null) ?: return@runCatching null
            runCatching {
                cls.getMethod("setConnectionPolicy", BluetoothDevice::class.java, Int::class.javaPrimitiveType!!)
                    .invoke(svc, device, CONNECTION_POLICY_ALLOWED)
            }
            val connected = cls.getMethod("connect", BluetoothDevice::class.java).invoke(svc, device) as? Boolean
            Log.i(TAG, "HidHostService.connect(${device.address}) direct=$connected")
            RfcommLog.i(context, TAG, "HidHostService.connect direct=$connected")
            connected
        }.getOrNull()
        if (directResult == true) return

        runCatching {
            val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
            adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    runCatching {
                        runCatching {
                            proxy.javaClass.getMethod(
                                "setConnectionPolicy",
                                BluetoothDevice::class.java,
                                Int::class.javaPrimitiveType!!,
                            ).invoke(proxy, device, CONNECTION_POLICY_ALLOWED)
                        }
                        val ok = proxy.javaClass.getMethod("connect", BluetoothDevice::class.java)
                            .invoke(proxy, device) as? Boolean
                        Log.i(TAG, "BluetoothHidHost.connect(${device.address}) proxy=$ok")
                        RfcommLog.i(context, TAG, "BluetoothHidHost.connect proxy=$ok")
                    }.onFailure {
                        Log.w(TAG, "BluetoothHidHost.connect failed", it)
                        RfcommLog.w(context, TAG, "BluetoothHidHost.connect failed: ${it.message}")
                    }
                    runCatching { adapter.closeProfileProxy(profile, proxy) }
                }

                override fun onServiceDisconnected(profile: Int) = Unit
            }, HID_HOST_PROFILE)
        }.onFailure {
            Log.w(TAG, "getProfileProxy(HID_HOST) failed", it)
        }
    }

    private fun a2dpAttributes(address: String): Any? = runCatching {
        val cls = audioDeviceAttributesClass ?: return null
        val ctor = cls.getConstructor(
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            String::class.java,
        )
        ctor.newInstance(ROLE_OUTPUT, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, address)
    }.getOrNull()

    private fun invokeVoid(target: Any, name: String, paramTypes: Array<Class<*>>, vararg args: Any?) {
        val m = target.javaClass.getMethod(name, *paramTypes)
        m.isAccessible = true
        m.invoke(target, *args)
    }

    private fun invokeBoolean(target: Any, name: String, paramTypes: Array<Class<*>>, vararg args: Any?): Boolean? =
        runCatching {
            val m = target.javaClass.getMethod(name, *paramTypes)
            m.isAccessible = true
            m.invoke(target, *args) as? Boolean
        }.getOrNull()

    private fun invokeInt(target: Any, name: String, paramTypes: Array<Class<*>>, vararg args: Any?): Int? =
        runCatching {
            val m = target.javaClass.getMethod(name, *paramTypes)
            m.isAccessible = true
            m.invoke(target, *args) as? Int
        }.getOrNull()
}
