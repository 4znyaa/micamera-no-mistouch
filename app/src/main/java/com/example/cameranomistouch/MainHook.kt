package com.example.cameranomistouch

import android.content.ContentResolver
import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEventListener
import android.os.Handler
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class MainHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[CameraNoMistouch]"
        private const val CAMERA_PKG = "com.android.camera"

        // 只匹配「防误触」相关，不能裸匹配 touch（相机有 touch-to-focus）
        private val MISTOUCH = Regex("(?i).*(mistouch|mis_touch|anti_mistouch|no_mistouch|pocket|防误触).*")

        // 同一条日志只打一次，避免相机频繁读传感器/设置时刷屏
        private val loggedKeys: MutableSet<String> =
            java.util.Collections.synchronizedSet(HashSet<String>())

        private fun log(msg: String) = XposedBridge.log("$TAG $msg")

        private fun logOnce(tag: String, msg: String) {
            if (loggedKeys.add(tag)) log(msg)
        }

        private fun isMistouchKey(key: String?): Boolean =
            key != null && MISTOUCH.matches(key)
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != CAMERA_PKG) return
        log("相机进程已加载")
        safe("blockProximitySensor") { blockProximitySensor(lpparam) }
        safe("forceMistouchPrefs") { forceMistouchPrefs(lpparam) }
        safe("forceMistouchSettings") { forceMistouchSettings(lpparam) }
        log("hook 完成")
    }

    private fun safe(name: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            log("$name 出错: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 统一入口：缺失的方法/类只记日志，不影响其他 hook */
    private fun hook(clazz: Class<*>, name: String, vararg typesAndCallback: Any?) {
        safe("hook ${clazz.name}.$name") {
            XposedHelpers.findAndHookMethod(clazz, name, *typesAndCallback)
        }
    }

    private fun invokeDelegate(target: Any, method: Method, args: Array<out Any?>?): Any? {
        return try {
            method.invoke(target, *(args ?: emptyArray<Any?>()))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    // ==================== 方案A：拦距离传感器 ====================

    private fun blockProximitySensor(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val clazz = try {
            XposedHelpers.findClass("android.hardware.SensorManager", cl)
        } catch (t: Throwable) {
            log("找不到 SensorManager: ${t.message}")
            return
        }

        // args: [0]=listener, [1]=sensor。只有代理/游戏手柄等非距离传感器放行
        val blockCallback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val sensor = param.args.getOrNull(1) as? Sensor ?: return
                if (sensor.type != Sensor.TYPE_PROXIMITY) return
                val methodName = param.method?.name ?: "?"
                logOnce(
                    "sensor:$methodName:${sensor.name}",
                    "已拦截距离传感器注册: ${sensor.name} via $methodName"
                )
                // registerListener* 返回 boolean；registerListenerImpl 视版本可能为 void/boolean
                val returnType = (param.method as? Method)?.returnType
                param.result =
                    if (returnType == java.lang.Boolean.TYPE) java.lang.Boolean.FALSE else null
            }
        }

        val intType = Int::class.javaPrimitiveType!!
        val listenerType = SensorEventListener::class.java
        val sensorType = Sensor::class.java
        val handlerType = Handler::class.java

        // 公开重载：命中后直接跳过原方法
        val publicOverloads: List<Array<Class<*>>> = listOf(
            arrayOf(listenerType, sensorType, intType),
            arrayOf(listenerType, sensorType, intType, handlerType),
            arrayOf(listenerType, sensorType, intType, intType),
            arrayOf(listenerType, sensorType, intType, intType, handlerType),
        )
        for (types in publicOverloads) {
            hook(clazz, "registerListener", *types, blockCallback)
        }

        // 隐藏实现：绕过 SensorManager 公开方法（或反射调用）时的兜底
        hook(
            clazz, "registerListenerImpl",
            listenerType, sensorType, intType, handlerType, intType, intType,
            blockCallback
        )
    }

    // ==================== 方案B：强关 SharedPreferences ====================

    private fun forceMistouchPrefs(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val prefs = param.result as? SharedPreferences ?: return
                if (Proxy.isProxyClass(prefs.javaClass)) return
                param.result = wrapPreferences(prefs)
                logOnce(
                    "prefs:${prefs.javaClass.name}",
                    "已包装 SharedPreferences: ${prefs.javaClass.name}"
                )
            }
        }

        // Activity/Application 走 ContextWrapper；其 mBase 通常是 ContextImpl。
        // 两处都挂，靠 Proxy.isProxyClass 防止重复包装。
        val prefsClasses = listOf("android.app.ContextImpl", "android.content.ContextWrapper")
        for (className in prefsClasses) {
            val clazz = try {
                XposedHelpers.findClass(className, cl)
            } catch (t: Throwable) {
                log("找不到 $className: ${t.message}")
                continue
            }
            hook(
                clazz, "getSharedPreferences",
                String::class.java, Int::class.javaPrimitiveType, callback
            )
            hook(clazz, "getPreferences", Int::class.javaPrimitiveType, callback)
        }
    }

    private fun wrapPreferences(delegate: SharedPreferences): SharedPreferences {
        val handler = InvocationHandler { _, method, args ->
            val name = method.name
            val key = args?.getOrNull(0) as? String
            if (key != null && isMistouchKey(key)) {
                when (name) {
                    "getBoolean" -> return@InvocationHandler false
                    "getInt" -> return@InvocationHandler 0
                    "getLong" -> return@InvocationHandler 0L
                    "getFloat" -> return@InvocationHandler 0f
                    "getString" -> return@InvocationHandler null
                    "getStringSet" -> return@InvocationHandler emptySet<String>()
                    "contains" -> return@InvocationHandler true
                }
            }
            if (name == "edit") {
                val editor = invokeDelegate(delegate, method, args) as? SharedPreferences.Editor
                if (editor != null) return@InvocationHandler wrapEditor(editor)
            }
            invokeDelegate(delegate, method, args)
        }
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
            handler
        ) as SharedPreferences
    }

    private fun wrapEditor(delegate: SharedPreferences.Editor): SharedPreferences.Editor {
        val handler = InvocationHandler { proxy, method, args ->
            val name = method.name
            val key = args?.getOrNull(0) as? String
            if (key != null && isMistouchKey(key)) {
                // 写侧也强改：无论相机想写 true 还是 false，最终都落盘为「关」
                when (name) {
                    "putBoolean" -> {
                        delegate.putBoolean(key, false)
                        logOnce("prefs:putBoolean:$key", "已强制关闭 SharedPreferences.putBoolean: $key")
                        return@InvocationHandler proxy
                    }
                    "putInt" -> {
                        delegate.putInt(key, 0)
                        logOnce("prefs:putInt:$key", "已强制关闭 SharedPreferences.putInt: $key")
                        return@InvocationHandler proxy
                    }
                    "putLong" -> {
                        delegate.putLong(key, 0L)
                        logOnce("prefs:putLong:$key", "已强制关闭 SharedPreferences.putLong: $key")
                        return@InvocationHandler proxy
                    }
                    "putFloat" -> {
                        delegate.putFloat(key, 0f)
                        logOnce("prefs:putFloat:$key", "已强制关闭 SharedPreferences.putFloat: $key")
                        return@InvocationHandler proxy
                    }
                    "putString" -> {
                        delegate.putString(key, "")
                        logOnce("prefs:putString:$key", "已强制关闭 SharedPreferences.putString: $key")
                        return@InvocationHandler proxy
                    }
                    "putStringSet" -> {
                        delegate.putStringSet(key, emptySet())
                        logOnce("prefs:putStringSet:$key", "已强制关闭 SharedPreferences.putStringSet: $key")
                        return@InvocationHandler proxy
                    }
                }
            }
            invokeDelegate(delegate, method, args)
        }
        return Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
            handler
        ) as SharedPreferences.Editor
    }

    // ==================== 方案C：强关 Settings 同名项 ====================

    private fun forceMistouchSettings(lpparam: XC_LoadPackage.LoadPackageParam) {
        val cl = lpparam.classLoader
        val namespaces = listOf(
            "android.provider.Settings\$System",
            "android.provider.Settings\$Secure",
            "android.provider.Settings\$Global",
        )
        val resolverType = ContentResolver::class.java
        val stringType = String::class.java

        for (className in namespaces) {
            val clazz = try {
                XposedHelpers.findClass(className, cl)
            } catch (t: Throwable) {
                log("找不到 $className: ${t.message}")
                continue
            }
            val shortName = className.substringAfterLast('$')

            for (methodName in listOf("getInt", "getLong", "getFloat", "getString")) {
                val callback = object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = param.args.getOrNull(1) as? String ?: return
                        if (!isMistouchKey(key)) return
                        param.result = when (methodName) {
                            "getInt" -> 0
                            "getLong" -> 0L
                            "getFloat" -> 0f
                            "getString" -> ""
                            else -> null
                        }
                        logOnce(
                            "settings:$shortName:$methodName:$key",
                            "已拦截 Settings.$shortName.$methodName: $key -> ${param.result}"
                        )
                    }
                }

                // getX(ContentResolver, String)
                hook(clazz, methodName, resolverType, stringType, callback)

                // getInt/getLong/getFloat 还有 (ContentResolver, String, def) 重载
                val defType = when (methodName) {
                    "getInt" -> Int::class.javaPrimitiveType
                    "getLong" -> Long::class.javaPrimitiveType
                    "getFloat" -> Float::class.javaPrimitiveType
                    else -> null
                }
                if (defType != null) {
                    hook(clazz, methodName, resolverType, stringType, defType, callback)
                }
            }
        }
    }
}
