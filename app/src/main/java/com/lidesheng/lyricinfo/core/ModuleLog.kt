package com.lidesheng.lyricinfo.core

import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference

internal object ModuleLog {
    private const val INFO = 4
    private const val WARN = 5
    private const val ERROR = 6

    @Volatile
    private var moduleRef: WeakReference<XposedModule>? = null

    fun attach(module: XposedModule) {
        moduleRef = WeakReference(module)
    }

    fun i(tag: String, message: String) {
        moduleRef?.get()?.log(INFO, tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        val module = moduleRef?.get() ?: return
        if (throwable == null) {
            module.log(WARN, tag, message)
        } else {
            module.log(WARN, tag, message, throwable)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val module = moduleRef?.get() ?: return
        if (throwable == null) {
            module.log(ERROR, tag, message)
        } else {
            module.log(ERROR, tag, message, throwable)
        }
    }
}
