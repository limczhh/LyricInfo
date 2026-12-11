package com.lidesheng.lyricinfo.providers.saltplayer

import com.lidesheng.lyricinfo.core.LyricProvider
import com.lidesheng.lyricinfo.core.ModuleLog
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.reflect.Modifier

class SaltPlayerProvider : LyricProvider {

    companion object {
        private const val TAG = "LyricInfo"
        private const val PACKAGE_NAME = "com.salt.music"
        private const val MUSIC_CONTROLLER_CLASS = "com.salt.music.service.MusicController"
    }

    override val packageName = PACKAGE_NAME

    override fun onAppLoaded(module: XposedModule, param: PackageLoadedParam) {
        ModuleLog.attach(module)
        try {
            val helperClass = findLyricInfoHelperClass(param.defaultClassLoader)
            enableNativeLyricInfo(helperClass)
            ModuleLog.i(TAG, "[SaltPlayer] ✓ Enabled native lyricInfo (${helperClass.name})")
        } catch (t: Throwable) {
            ModuleLog.e(TAG, "[SaltPlayer] ✗ Enable native lyricInfo failed", t)
        }
    }

    private fun findLyricInfoHelperClass(classLoader: ClassLoader): Class<*> {
        val controllerClass = Class.forName(MUSIC_CONTROLLER_CLASS, false, classLoader)
        val longType = Long::class.javaPrimitiveType
        val charType = Char::class.javaPrimitiveType
        return controllerClass.declaredFields
            .asSequence()
            .filter { Modifier.isStatic(it.modifiers) }
            .map { it.type }
            .distinct()
            .singleOrNull { type ->
                type.declaredMethods.any { m ->
                    m.returnType == Void.TYPE &&
                        m.parameterTypes.contentEquals(arrayOf(StringBuilder::class.java, longType, charType, charType))
                }
            } ?: error("LyricInfo helper class not found on $MUSIC_CONTROLLER_CLASS")
    }

    private fun enableNativeLyricInfo(helperClass: Class<*>) {
        val staticFields = helperClass.declaredFields.filter { Modifier.isStatic(it.modifiers) }
        for (field in staticFields) {
            field.isAccessible = true
            when (field.type) {
                Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> {
                    field.set(null, true)
                    return
                }
            }
            val lazyInstance = field.get(null) ?: continue
            val getValueMethod = lazyInstance.javaClass.declaredMethods.firstOrNull {
                it.name == "getValue" && it.parameterCount == 0
            } ?: continue
            getValueMethod.isAccessible = true

            val valueField = lazyInstance.javaClass.declaredFields.firstOrNull { f ->
                !Modifier.isStatic(f.modifiers) && f.type == Any::class.java && run {
                    f.isAccessible = true
                    f.get(lazyInstance) !== lazyInstance
                }
            } ?: continue
            valueField.set(lazyInstance, java.lang.Boolean.TRUE)
            check(getValueMethod.invoke(lazyInstance) == true) {
                "Lazy gate verification failed on ${helperClass.name}.${field.name}"
            }
            return
        }
        error("LyricInfo gate field not found on ${helperClass.name}")
    }
}
