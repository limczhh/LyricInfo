package com.lidesheng.lyricinfo.providers.netease

import android.media.MediaMetadata
import android.os.Bundle
import com.lidesheng.lyricinfo.core.BaseLyricProvider
import com.lidesheng.lyricinfo.core.LyricResult
import com.lidesheng.lyricinfo.core.ModuleLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class NeteaseProvider : BaseLyricProvider() {

    companion object {
        private const val TAG = "LyricInfo"
        const val PACKAGE_NAME = "com.netease.cloudmusic"
        const val HONOR_PACKAGE_NAME = "com.hihonor.cloudmusic"
    }

    override val packageName = PACKAGE_NAME
    override val packageNames = listOf(PACKAGE_NAME, HONOR_PACKAGE_NAME)
    override val processNames = listOf(PACKAGE_NAME, "$PACKAGE_NAME:play", HONOR_PACKAGE_NAME)

    private val compatHookHandles = mutableListOf<XposedInterface.HookHandle>()
    private val metadataCache = ConcurrentHashMap<String, NeteaseApi.SongMetadata>()
    private val metadataRequestedIds = ConcurrentHashMap.newKeySet<String>()
    private val missingMediaIdLogged = AtomicBoolean(false)
    private val metadataExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LyricInfo-NeteaseMetadata").apply { isDaemon = true }
    }

    override fun onAppLoaded(module: XposedModule, param: PackageLoadedParam) {
        super.onAppLoaded(module, param)
        hookCompatMetadata(module, param.defaultClassLoader)
    }

    override fun replaceHooks(
        module: XposedModule,
        param: PackageLoadedParam,
        oldHooks: List<XposedInterface.HookHandle>
    ): List<XposedInterface.HookHandle> {
        val baseHooks = super.replaceHooks(module, param, oldHooks)
        compatHookHandles.forEach { it.unhook() }
        compatHookHandles.clear()
        hookCompatMetadata(module, param.defaultClassLoader)
        return baseHooks + compatHookHandles
    }

    override fun onDestroy() {
        compatHookHandles.forEach { it.unhook() }
        compatHookHandles.clear()
        metadataExecutor.shutdownNow()
        metadataCache.clear()
        metadataRequestedIds.clear()
        super.onDestroy()
    }

    override fun resolveTrackMetadata(bundle: Bundle): TrackMetadata? {
        val songId = readMediaId(bundle)
        if (songId.isBlank()) {
            if (missingMediaIdLogged.compareAndSet(false, true)) {
                ModuleLog.w(TAG, "[Netease] No stable Media ID; skip LyricInfo")
            }
            return null
        }

        metadataCache[songId]?.let { metadata ->
            return TrackMetadata(
                songName = metadata.songName,
                artist = metadata.artist,
                album = metadata.album,
                songId = metadata.songId
            )
        }
        loadCachedLyric(songId)?.let { cached ->
            return TrackMetadata(
                songName = cached.songName,
                artist = cached.artist,
                album = cached.album,
                songId = songId
            )
        }
        requestSongMetadata(songId)
        return null
    }

    override fun resolvePendingTrackMetadata(bundle: Bundle): TrackMetadata? {
        val songId = readMediaId(bundle)
        if (songId.isBlank()) return null
        return TrackMetadata(
            songName = "",
            artist = "",
            album = "",
            songId = songId,
            cacheKey = songId
        )
    }

    private fun readMediaId(bundle: Bundle): String {
        val stringId = bundle.getCharSequence(MediaMetadata.METADATA_KEY_MEDIA_ID)
            ?.toString()
            ?.trim()
            .orEmpty()
        val songId = if (stringId.isNotBlank()) {
            stringId
        } else {
            runCatching { bundle.getLong(MediaMetadata.METADATA_KEY_MEDIA_ID) }
                .getOrDefault(0L)
                .takeIf { it > 0L }
                ?.toString()
                .orEmpty()
        }
        return songId.takeIf { it.toLongOrNull()?.let { value -> value > 0L } == true }.orEmpty()
    }

    private fun requestSongMetadata(songId: String) {
        if (metadataCache.containsKey(songId) || !metadataRequestedIds.add(songId)) return

        ModuleLog.i(TAG, "[Netease] Query song metadata: id=$songId")
        metadataExecutor.execute {
            try {
                if (!isProviderActive()) return@execute
                val metadata = NeteaseApi.fetchSongMetadata(songId.toLong())
                if (!isProviderActive()) return@execute
                if (metadata == null) {
                    ModuleLog.w(TAG, "[Netease] No song metadata: id=$songId")
                    return@execute
                }

                metadataCache[songId] = metadata
                val track = TrackMetadata(
                    songName = metadata.songName,
                    artist = metadata.artist,
                    album = metadata.album,
                    songId = metadata.songId
                )
                ModuleLog.i(TAG, "[Netease] [Song] ${track.songName} - ${track.artist}")
                requestLyric(track, " (metadata)")
                publishLyricState(track, lyricCache[track.cacheKey])
            } catch (e: Exception) {
                ModuleLog.e(TAG, "[Netease] ✗ Query song metadata: id=$songId", e)
            }
        }
    }

    private fun hookCompatMetadata(module: XposedModule, classLoader: ClassLoader) {
        try {
            val builderClass = classLoader.loadClass(
                "android.support.v4.media.MediaMetadataCompat\$Builder"
            )
            val buildMethod = builderClass.getDeclaredMethod("build")
            val bundleField = builderClass.getDeclaredField("mBundle").apply {
                isAccessible = true
            }
            module.deoptimize(buildMethod)

            val handle = module.hook(buildMethod).intercept { chain ->
                try {
                    val bundle = bundleField.get(chain.thisObject) as Bundle
                    val track = injectLyricInfo(bundle, " (compatBuilder)")
                    invalidateCompatMetadataTarget(track)
                } catch (e: Exception) {
                    ModuleLog.e(TAG, "[Netease] ✗ Inject Compat Builder", e)
                }
                chain.proceed()
            }
            compatHookHandles.add(handle)
            ModuleLog.i(TAG, "[Netease] ✓ Hooked MediaMetadataCompat.Builder.build()")
        } catch (e: Exception) {
            ModuleLog.e(TAG, "[Netease] ✗ Hook Compat Builder", e)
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
            val bundleField = metadataClass.getDeclaredField("mBundle").apply {
                isAccessible = true
            }
            module.deoptimize(setMetadataMethod)

            val handle = module.hook(setMetadataMethod).intercept { chain ->
                try {
                    val metadata = chain.getArg(0)
                    if (metadata != null) {
                        val bundle = bundleField.get(metadata) as Bundle
                        observeCompatMetadata(
                            session = chain.thisObject,
                            metadata = metadata,
                            bundle = bundle,
                            setMetadataMethod = setMetadataMethod,
                            logSuffix = " (compatSession)"
                        )
                    }
                } catch (e: Exception) {
                    ModuleLog.e(TAG, "[Netease] ✗ Inject Compat Session", e)
                }
                chain.proceed()
            }
            compatHookHandles.add(handle)
            ModuleLog.i(TAG, "[Netease] ✓ Hooked MediaSessionCompat.setMetadata()")
            hookCompatSessionRelease(
                module,
                sessionClass,
                compatHookHandles,
                TAG
            )
        } catch (e: Exception) {
            ModuleLog.e(TAG, "[Netease] ✗ Hook Compat Session", e)
        }
    }

    override fun fetchLyric(mediaId: String, title: String?, artist: String?): LyricResult? {
        val id = mediaId.toLongOrNull()
        if (id == null) {
            ModuleLog.w(TAG, "[Netease] Invalid ID: $mediaId")
            return null
        }
        return NeteaseApi.fetchLyric(id)
    }
}
