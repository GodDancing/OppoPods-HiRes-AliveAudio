package moe.chenxy.oppopods.hook

import android.os.Binder
import android.os.Build
import android.os.Process
import moe.chenxy.oppopods.config.ConfigManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 在 `system_server` 单点隔离 HyperOS 的音效管家（`QcomEffectPresenter`）：
 *
 * 1. 当小米后台音效管家进程（`com.android.systemui`、`com.miui.powerkeeper`、
 *    `com.miui.securitycenter`、`com.milink.service`、`com.miui.misound`）跨进程查询
 *    `AudioService.isSpatializerEnabled()` 时，在手机端空间音频启用期间返回 `false`，
 *    使其认为空间音频未开启，从而不再向 `audioserver` 发送 `effect_switch_fade=true`
 *    （避免底层 `PAL` 触发 `muteActiveRxStream(1)` 硬静音 ~420ms），也不再轰炸关闭请求。
 *    所有音乐 App、`com.android.bluetooth`、`OppoPods` 和系统设置仍看到真实状态。
 * 2. 拦截 `system_server` 进程自身的 `AudioSystem.setParameters("effect_switch_fade=true")`。
 * 3. 拦截所有非 `BLUETOOTH_UID` 对 `SpatializerHelper.setFeatureEnabled(false)` 的调用，
 *    始终放行 `com.android.bluetooth`（UID 1002，即 OppoPods 自身手动关闭或耳机断连）。
 */
object SpatializerGuardHook : HookContext() {
    private const val TAG = "OppoPods-SpatialGuard"
    private val callingUidTls = ThreadLocal<Int?>()
    private val pidNameCache = ConcurrentHashMap<Int, String>()

    private val EFFECT_MANAGER_PREFIXES = arrayOf(
        "com.android.systemui",
        "com.miui.powerkeeper",
        "com.miui.securitycenter",
        "com.milink.service",
        "com.miui.misound"
    )

    @Volatile
    private var spatializerHelperRef: Any? = null
    @Volatile
    private var mFeatureEnabledField: java.lang.reflect.Field? = null

    private fun isSpatializerCurrentlyEnabled(): Boolean {
        val helper = spatializerHelperRef ?: return false
        return runCatching { mFeatureEnabledField?.getBoolean(helper) }.getOrNull() ?: false
    }

    private fun getProcessName(pid: Int): String {
        if (pid <= 0) return ""
        pidNameCache[pid]?.let { return it }
        val name = runCatching {
            File("/proc/$pid/cmdline").readText().substringBefore('\u0000').trim()
        }.getOrDefault("")
        if (name.isNotEmpty()) {
            if (pidNameCache.size > 256) pidNameCache.clear()
            pidNameCache[pid] = name
        }
        return name
    }

    private fun isEffectManagerProcess(procName: String): Boolean {
        if (procName.isEmpty()) return false
        return EFFECT_MANAGER_PREFIXES.any { prefix ->
            procName == prefix || procName.startsWith("$prefix:") || procName.startsWith("$prefix.")
        }
    }

    override fun onHook() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (packageName != "android") return

        hookAudioSystemEffectSwitchFade()
        hookSystemServer()
    }

    private fun hookAudioSystemEffectSwitchFade() {
        runCatching {
            val audioSysCls = findClass("android.media.AudioSystem")
            audioSysCls.declaredMethods
                .filter { it.name == "setParameters" && it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java }
                .forEach { method ->
                    method.isAccessible = true
                    hookBefore(method) {
                        val kv = args.getOrNull(0) as? String ?: return@hookBefore
                        if (!kv.contains("effect_switch_fade")) return@hookBefore
                        if (!ConfigManager.phoneSpatialAudio()) return@hookBefore
                        if (!isSpatializerCurrentlyEnabled()) return@hookBefore
                        Log.i(TAG, "Blocked AudioSystem.setParameters($kv) in system_server")
                        result = 0 // AudioSystem.SUCCESS
                    }
                }
            Log.i(TAG, "Hooked AudioSystem.setParameters(effect_switch_fade) in system_server")
        }.onFailure {
            Log.w(TAG, "hook AudioSystem.setParameters failed in system_server", it)
        }
    }

    private fun hookSystemServer() {
        // 1. Single-point isolation: hide Spatializer enabled state from Xiaomi effect manager processes
        runCatching {
            val audioServiceCls = findClass("com.android.server.audio.AudioService")
            var hookedIsEnabled = 0
            audioServiceCls.declaredMethods
                .filter { it.name == "isSpatializerEnabled" && it.parameterTypes.isEmpty() }
                .forEach { method ->
                    method.isAccessible = true
                    hookBefore(method) {
                        if (!ConfigManager.phoneSpatialAudio()) return@hookBefore
                        val callingPid = Binder.getCallingPid()
                        if (callingPid == Process.myPid()) return@hookBefore
                        val callingUid = Binder.getCallingUid()
                        if (callingUid == Process.BLUETOOTH_UID) return@hookBefore
                        val procName = getProcessName(callingPid)
                        if (isEffectManagerProcess(procName)) {
                            Log.i(TAG, "Masked isSpatializerEnabled=false for $procName (pid=$callingPid, uid=$callingUid)")
                            result = false
                        }
                    }
                    hookedIsEnabled++
                }
            Log.i(TAG, "Hooked AudioService.isSpatializerEnabled ($hookedIsEnabled) in system_server")

            // 2. Capture real caller UID before AudioService.setSpatializerEnabled clears calling identity
            audioServiceCls.declaredMethods
                .filter { it.name == "setSpatializerEnabled" && it.parameterTypes.size == 1 }
                .forEach { method ->
                    method.isAccessible = true
                    hookBefore(method) {
                        callingUidTls.set(Binder.getCallingUid())
                    }
                    hookAfter(method) {
                        callingUidTls.remove()
                    }
                }
        }.onFailure {
            Log.w(TAG, "hook AudioService spatializer methods failed", it)
        }

        // 3. Single choke point: block non-Bluetooth setFeatureEnabled(false) while Spatializer is active
        runCatching {
            val helperCls = findClass("com.android.server.audio.SpatializerHelper")
            val isEnabledField = runCatching {
                helperCls.getDeclaredField("mFeatureEnabled").apply { isAccessible = true }
            }.getOrNull()
            mFeatureEnabledField = isEnabledField

            helperCls.declaredMethods
                .filter { it.name == "setFeatureEnabled" && it.parameterTypes.size == 1 }
                .forEach { method ->
                    method.isAccessible = true
                    hookBefore(method) {
                        val helper = instance ?: return@hookBefore
                        spatializerHelperRef = helper
                        val enable = args.getOrNull(0) as? Boolean ?: return@hookBefore
                        if (enable) return@hookBefore
                        if (!ConfigManager.phoneSpatialAudio()) return@hookBefore

                        val realUid = callingUidTls.get() ?: Binder.getCallingUid()
                        // Always allow com.android.bluetooth (OppoPods) to disable Spatializer
                        if (realUid == Process.BLUETOOTH_UID) return@hookBefore

                        val currentlyEnabled = runCatching {
                            isEnabledField?.getBoolean(helper)
                        }.getOrNull() ?: true
                        if (!currentlyEnabled) return@hookBefore

                        Log.i(TAG, "Blocked SpatializerHelper.setFeatureEnabled(false) realUid=$realUid")
                        result = null
                    }
                }
            Log.i(TAG, "SpatializerGuardHook active in system_server (android)")
        }.onFailure {
            Log.w(TAG, "SpatializerGuardHook system_server hook failed", it)
        }
    }
}
