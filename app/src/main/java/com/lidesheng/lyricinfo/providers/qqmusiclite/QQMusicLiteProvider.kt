package com.lidesheng.lyricinfo.providers.qqmusiclite

import android.media.MediaMetadata
import android.os.Bundle
import com.lidesheng.lyricinfo.core.BaseLyricProvider
import com.lidesheng.lyricinfo.core.LyricNormalizer
import com.lidesheng.lyricinfo.core.LyricResult
import com.lidesheng.lyricinfo.core.ModuleLog
import com.lidesheng.lyricinfo.providers.qqmusic.QQMusicApi
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

class QQMusicLiteProvider : BaseLyricProvider() {

    companion object {
        private const val TAG = "LyricInfo"
        private const val PACKAGE_NAME = "com.tencent.freemusic"
        private const val OPEN_API_SDK_CLASS = "com.tencent.qqmusic.openapisdk.core.OpenApiSDK"
        private const val CACHE_POLL_ATTEMPTS = 2
        private const val CACHE_POLL_DELAY_MS = 300L
        private val QRC_CONTENT_REGEX = Regex("""LyricContent="([\s\S]*?)"""")
    }

    override val packageName = PACKAGE_NAME

    private val liteHookHandles = mutableListOf<XposedInterface.HookHandle>()
    private var lyricCacheDir: File? = null

    @Volatile
    private var appClassLoader: ClassLoader? = null

    @Volatile
    private var getPlayerApiMethod: Method? = null

    @Volatile
    private var openApiSdkInstance: Any? = null

    override fun onAppLoaded(module: XposedModule, param: PackageLoadedParam) {
        appClassLoader = param.defaultClassLoader
        lyricCacheDir = File(param.applicationInfo.dataDir, "cache/lyric")
        super.onAppLoaded(module, param)
        hookCompatMetadata(module, param.defaultClassLoader)
    }

    override fun replaceHooks(
        module: XposedModule,
        param: PackageLoadedParam,
        oldHooks: List<XposedInterface.HookHandle>
    ): List<XposedInterface.HookHandle> {
        appClassLoader = param.defaultClassLoader
        lyricCacheDir = File(param.applicationInfo.dataDir, "cache/lyric")
        liteHookHandles.forEach { it.unhook() }
        liteHookHandles.clear()
        val baseHandles = super.replaceHooks(module, param, oldHooks)
        hookCompatMetadata(module, param.defaultClassLoader)
        return baseHandles + liteHookHandles
    }

    override fun resolveTrackMetadata(bundle: Bundle): TrackMetadata? = readCurrentTrackMetadata()

    override fun fetchLyric(mediaId: String, title: String?, artist: String?): LyricResult? {
        if (!mediaId.all(Char::isDigit) || mediaId.isEmpty()) return null
        return readCachedLyric(mediaId) ?: QQMusicApi.fetchLyric(mediaId)
    }

    private fun readCachedLyric(songId: String): LyricResult? {
        val dir = lyricCacheDir ?: return null
        val mainFile = waitForCacheFile(dir, songId) ?: return null
        return runCatching {
            val rawMain = mainFile.readText(Charsets.UTF_8)
            val lyricText = extractQrcContent(rawMain) ?: rawMain
            val mainResult = LyricNormalizer.normalize(lyricText) ?: return null

            val transFile = File(dir, "$songId.trans")
            val transText = if (transFile.isFile && transFile.length() > 0L) {
                val rawTrans = transFile.readText(Charsets.UTF_8)
                val extractedTrans = extractQrcContent(rawTrans) ?: rawTrans
                LyricNormalizer.normalize(extractedTrans)?.lyric
            } else {
                null
            }

            val romaFile = File(dir, "$songId.roma")
            val romaText = if (romaFile.isFile && romaFile.length() > 0L) {
                val rawRoma = romaFile.readText(Charsets.UTF_8)
                val extractedRoma = extractQrcContent(rawRoma) ?: rawRoma
                LyricNormalizer.normalize(extractedRoma)?.preferredLane()
            } else {
                null
            }

            mainResult.copy(
                translation = transText?.takeIf { it.isNotBlank() } ?: mainResult.translation,
                roma = romaText?.takeIf { it.isNotBlank() } ?: mainResult.roma
            )
        }.onFailure {
            ModuleLog.w(TAG, "[QQMusicLite] Failed to parse local cache: ${mainFile.name}", it)
        }.getOrNull()
    }

    private fun waitForCacheFile(dir: File, songId: String): File? {
        for (attempt in 0 until CACHE_POLL_ATTEMPTS) {
            if (dir.isDirectory) {
                val file = sequenceOf("$songId.qrc", "$songId.lrc")
                    .map { File(dir, it) }
                    .firstOrNull { it.isFile && it.length() > 0L }
                if (file != null) return file
            }
            if (attempt + 1 < CACHE_POLL_ATTEMPTS && isProviderActive()) {
                try {
                    Thread.sleep(CACHE_POLL_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
        return null
    }

    private fun extractQrcContent(xml: String): String? {
        val raw = QRC_CONTENT_REGEX.find(xml)?.groupValues?.getOrNull(1) ?: return null
        return raw
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private fun readCurrentTrackMetadata(): TrackMetadata? {
        val songInfo = getCurrentSongInfo() ?: return null
        val songIdNum = invokeNoArg(songInfo, "getSongId") as? Long ?: 0L
        if (songIdNum <= 0L) return null
        val songId = songIdNum.toString()

        val songName = (invokeNoArg(songInfo, "getSongName") as? String)?.trim().orEmpty()
        val artist = (invokeNoArg(songInfo, "getSingerName") as? String)?.trim().orEmpty()
        val album = (invokeNoArg(songInfo, "getAlbumName") as? String)?.trim().orEmpty()
        return TrackMetadata(
            songName = songName,
            artist = artist,
            album = album,
            songId = songId,
            cacheKey = songId
        )
    }

    private fun getCurrentSongInfo(): Any? = runCatching {
        val classLoader = appClassLoader ?: return null
        val method = getPlayerApiMethod ?: classLoader
            .loadClass(OPEN_API_SDK_CLASS)
            .getMethod("getPlayerApi")
            .also { m ->
                getPlayerApiMethod = m
                if (!Modifier.isStatic(m.modifiers)) {
                    openApiSdkInstance = m.declaringClass.declaredFields
                        .firstOrNull { Modifier.isStatic(it.modifiers) && it.type == m.declaringClass }
                        ?.apply { isAccessible = true }
                        ?.get(null)
                }
            }
        val receiver = if (Modifier.isStatic(method.modifiers)) null else openApiSdkInstance
        val playerApi = method.invoke(receiver) ?: return null
        invokeNoArg(playerApi, "getCurrentSongInfo")
    }.onFailure {
        ModuleLog.w(TAG, "[QQMusicLite] getCurrentSongInfo failed", it)
    }.getOrNull()

    private fun invokeNoArg(target: Any, methodName: String): Any? =
        runCatching { target.javaClass.getMethod(methodName).invoke(target) }.getOrNull()

    private fun findFieldByType(clazz: Class<*>, fieldType: Class<*>): Field? =
        clazz.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == fieldType }
            ?.apply { isAccessible = true }

    private fun hookCompatMetadata(module: XposedModule, classLoader: ClassLoader) {
        try {
            val builderClass = classLoader.loadClass(
                "android.support.v4.media.MediaMetadataCompat\$Builder"
            )
            val buildMethod = builderClass.getDeclaredMethod("build")
            val bundleField = findFieldByType(builderClass, Bundle::class.java)
                ?: error("Bundle field not found on ${builderClass.name}")
            module.deoptimize(buildMethod)

            val handle = module.hook(buildMethod).intercept { chain ->
                try {
                    val bundle = bundleField.get(chain.thisObject) as? Bundle
                    if (bundle != null) {
                        val track = injectLyricInfo(bundle, " (compatBuilder)")
                        invalidateCompatMetadataTarget(track)
                    }
                } catch (e: Exception) {
                    ModuleLog.e(TAG, "[QQMusicLite] ✗ Inject Compat Builder", e)
                }
                chain.proceed()
            }
            liteHookHandles.add(handle)
            ModuleLog.i(TAG, "[QQMusicLite] ✓ Hooked MediaMetadataCompat.Builder.build()")
        } catch (e: Exception) {
            ModuleLog.e(TAG, "[QQMusicLite] ✗ Hook Compat Builder", e)
        }

        try {
            val metadataClass = classLoader.loadClass(
                "android.support.v4.media.MediaMetadataCompat"
            )
            val sessionClass = classLoader.loadClass(
                "android.support.v4.media.session.MediaSessionCompat"
            )
            val setMetadataMethod = sessionClass.getDeclaredMethod(
                "setMetadata",
                metadataClass
            )
            val bundleField = findFieldByType(metadataClass, Bundle::class.java)
                ?: error("Bundle field not found on ${metadataClass.name}")
            val fwkMetadataField = findFieldByType(metadataClass, MediaMetadata::class.java)
            module.deoptimize(setMetadataMethod)

            val handle = module.hook(setMetadataMethod).intercept { chain ->
                try {
                    val metadata = chain.getArg(0)
                    if (metadata != null) {
                        val bundle = bundleField.get(metadata) as? Bundle
                        if (bundle != null) {
                            observeCompatMetadata(
                                session = chain.thisObject,
                                metadata = metadata,
                                bundle = bundle,
                                setMetadataMethod = setMetadataMethod,
                                logSuffix = " (compatSession)"
                            )
                            if (bundle.containsKey("lyricInfo")) {
                                fwkMetadataField?.set(metadata, null)
                            }
                        }
                    }
                } catch (e: Exception) {
                    ModuleLog.e(TAG, "[QQMusicLite] ✗ Inject Compat Session", e)
                }
                chain.proceed()
            }
            liteHookHandles.add(handle)
            ModuleLog.i(TAG, "[QQMusicLite] ✓ Hooked MediaSessionCompat.setMetadata()")
            hookCompatSessionRelease(
                module,
                sessionClass,
                liteHookHandles,
                TAG
            )
        } catch (e: Exception) {
            ModuleLog.e(TAG, "[QQMusicLite] ✗ Hook Compat Session", e)
        }
    }

    override fun onDestroy() {
        liteHookHandles.clear()
        lyricCacheDir = null
        appClassLoader = null
        getPlayerApiMethod = null
        openApiSdkInstance = null
        super.onDestroy()
    }
}
