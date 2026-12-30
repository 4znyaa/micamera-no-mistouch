package com.example.cameranomistouch

import android.content.ContentResolver
import android.hardware.Sensor
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[CameraNoMistouch]"
        private const val CAMERA_PKG = "com.android.camera"

        // 只匹配「防误触」相关，不能裸匹配 touch（相机有 touch-to-focus）
        private val MISTOUCH = Regex("(?i).*(mistouch|mis_touch|anti_mistouch|no_mistouch|pocket|防误触).*")

        private fun log(msg: String) = XposedBridge.log("$TAG $msg")
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != CAMERA_PKG) return
        log("相机进程已加载")
        safe { blockProximitySensor(lpparam) }
        safe { forceMistouchPrefs(lpparam) }
        safe { forceMistouchSettings(lpparam) }
        log("hook 完成")
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (t: Throwable) { log("出错: ${t.message}") }
    }

    // 方案A：拦距离传感器（不需要知道 key，防误触就是靠它触发）
    private fun blockProximitySensor(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val cb = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val sensor = param.args[1] as? Sensor ?: return
                if (sensor.type == Sensor.TYPE_PROXIMITY) {
                    log("拦截距离传感器注册: ${param.method.name}")
                    param.result = false
                }
            }
        }
        val EVENT = "android.hardware.SensorEventListener"
        val SENSOR = "android.hardware.Sensor"
        val HANDLER = "android.os.Handler"
        val INT = Int::class.javaPrimitiveType
        val sigs = listOf(
            arrayOf<Any>(EVENT, SENSOR, INT),
            arrayOf<Any>(EVENT, SENSOR, INT, HANDLER),
            arrayOf<Any>(EVENT, SENSOR, INT, INT),
            arrayOf<Any>(EVENT, SENSOR, INT, INT, HANDLER)
        )
        for (sig in sigs) {
            try {
                XposedHelpers.findAndHookMethod(
                    "android.hardware.SensorManager", cl, "registerListener", *(sig + cb))
                log("hook registerListener(${sig.size}参) ok")
            } catch (t: Throwable) { log("registerListener(${sig.size}参) 跳过: ${t.message}") }
        }
    }

    // 方案B：自动把「防误触」相关 SharedPreferences 的读取值强制成关闭
    private fun forceMistouchPrefs(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val spClass = try { XposedHelpers.findClass("android.app.SharedPreferencesImpl", cl) } catch (t: Throwable) { null } ?: return
        val cb = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val key = param.args[0] as? String ?: return
                if (MISTOUCH.matches(key)) {
                    log("强关 SharedPreferences[$key]")
                    param.result = when (param.method.name) {
                        "getBoolean" -> false
                        "getInt" -> 0
                        "getLong" -> 0L
                        "getFloat" -> 0f
                        "getString" -> "0"
                        else -> return
                    }
                }
            }
        }
        for (m in listOf("getBoolean", "getInt", "getLong", "getFloat", "getString")) {
            try {
                val types: Array<Any> = when (m) {
                    "getBoolean" -> arrayOf(String::class.java, Boolean::class.javaPrimitiveType)
                    "getInt" -> arrayOf(String::class.java, Int::class.javaPrimitiveType)
                    "getLong" -> arrayOf(String::class.java, Long::class.javaPrimitiveType)
                    "getFloat" -> arrayOf(String::class.java, Float::class.javaPrimitiveType)
                    else -> arrayOf(String::class.java, String::class.java)
                }
                XposedHelpers.findAndHookMethod(spClass, m, *(types + cb))
            } catch (t: Throwable) { log("SP $m 跳过: ${t.message}") }
        }
    }

    // 方案C：万一值是存在 Settings.System/Secure/Global 里
    private fun forceMistouchSettings(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val cb = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val key = param.args[1] as? String ?: return
                if (MISTOUCH.matches(key)) {
                    log("强关 Settings[$key]")
                    param.result = when (param.method.name) {
                        "getInt" -> 0
                        "getLong" -> 0L
                        "getString" -> "0"
                        else -> return
                    }
                }
          
