package com.lidesheng.lyricinfo.providers.saltplayer

import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SharedMemory
import com.lidesheng.lyricinfo.core.LyricCacheEntry
import com.lidesheng.lyricinfo.core.LyricFileCache
import com.lidesheng.lyricinfo.core.LyricInfoSerializer
import com.lidesheng.lyricinfo.core.LyricProvider
import com.lidesheng.lyricinfo.core.ModuleLog
import com.lidesheng.lyricinfo.core.PreparedLyric
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.enums.MatchType
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.query.matchers.FieldsMatcher
import org.luckypray.dexkit.result.ClassData
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

class SaltPlayerProvider : LyricProvider {

    private data class ResolvedMetadata(
        val track: SaltTrackIdentity,
        val relay: Boolean
    )

    companion object {
        private const val TAG = "LyricInfo"
        private const val LYRIC_INFO_KEY = "lyricInfo"
        private const val PACKAGE_NAME = "com.salt.music"
        private const val MIN_VALID_DEX_BYTES = 112L
        private const val REGISTER_PROVIDER_ACTION =
            "io.github.proify.lyricon.lyric.bridge.REGISTER_PROVIDER"
        private const val REMOTE_PLAYER_DESCRIPTOR =
            "io.github.proify.lyricon.provider.IRemotePlayer"
        private val SEARCH_PACKAGES = arrayOf("androidx.obf", "androidx.media3", "io.github.proify")
        private val DEX_ENTRY_NAME = Regex("""classes\d*\.dex""")

        @Volatile
        private var dexKitLoaded = false

        private fun loadDexKit() {
            if (dexKitLoaded) return
            synchronized(this) {
                if (dexKitLoaded) return
                System.loadLibrary("dexkit")
                dexKitLoaded = true
            }
        }
    }

    override val packageName = PACKAGE_NAME

    private val lyricCache = ConcurrentHashMap<String, PreparedLyric>()
    private val currentSong = AtomicReference<SaltTrackIdentity?>(null)
    private val mediaSessions = SaltMediaSessionRegistry()
    private val hookHandles = mutableListOf<XposedInterface.HookHandle>()
    private var fileCache: LyricFileCache? = null

    override fun onAppLoaded(module: XposedModule, param: PackageLoadedParam) {
        ModuleLog.attach(module)
        ModuleLog.i(TAG, "[Hook] ${param.packageName}")
        fileCache = LyricFileCache(File(param.applicationInfo.dataDir, "cache/lyric_info"))
        val classLoader = param.defaultClassLoader

        try {
            loadDexKit()
        } catch (t: Throwable) {
            ModuleLog.e(TAG, "[SaltPlayer] ✗ DexKit load failed", t)
            return
        }

        try {
            createDexKitBridge(param.applicationInfo.sourceDir, classLoader).use { bridge ->
                hookLyriconPipeline(module, classLoader, bridge)
            }
        } catch (t: Throwable) {
            ModuleLog.e(TAG, "[SaltPlayer] ✗ Hook Lyricon failed", t)
        }

        try {
            hookCurrentSong(module, classLoader)
        } catch (t: Throwable) {
            ModuleLog.e(TAG, "[SaltPlayer] ✗ Hook current Song failed", t)
        }

        hookMediaSession(module, classLoader)
    }

    private fun createDexKitBridge(sourceDir: String, classLoader: ClassLoader): DexKitBridge {
        val dexBytes = runCatching { readValidDexFiles(sourceDir) }
            .onFailure { ModuleLog.w(TAG, "[SaltPlayer] Read APK DEX entries failed", it) }
            .getOrNull()
        if (!dexBytes.isNullOrEmpty()) {
            return runCatching {
                DexKitBridge.create(dexBytes).also {
                    ModuleLog.i(TAG, "[SaltPlayer] DexKit opened ${dexBytes.size} valid DEX files")
                }
            }.getOrElse { err ->
                ModuleLog.w(TAG, "[SaltPlayer] DexKit bytes init failed, fallback to ClassLoader", err)
                DexKitBridge.create(classLoader, true)
            }
        }
        return runCatching { DexKitBridge.create(classLoader, true) }
            .getOrElse { DexKitBridge.create(sourceDir) }
    }

    private fun readValidDexFiles(apkPath: String): Array<ByteArray> {
        val result = mutableListOf<ByteArray>()
        ZipFile(apkPath).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory || !DEX_ENTRY_NAME.matches(entry.name)) continue
                if (entry.size in 0 until MIN_VALID_DEX_BYTES) {
                    ModuleLog.i(TAG, "[SaltPlayer] Skip tiny DEX ${entry.name} (${entry.size}B)")
                    continue
                }
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                if (bytes.size >= MIN_VALID_DEX_BYTES &&
                    bytes[0] == 'd'.code.toByte() &&
                    bytes[1] == 'e'.code.toByte() &&
                    bytes[2] == 'x'.code.toByte() &&
                    bytes[3] == '\n'.code.toByte()
                ) {
                    result += bytes
                } else {
                    ModuleLog.i(TAG, "[SaltPlayer] Skip invalid DEX ${entry.name} (${bytes.size}B)")
                }
            }
        }
        return result.toTypedArray()
    }

    override fun replaceHooks(
        module: XposedModule,
        param: PackageLoadedParam,
        oldHooks: List<XposedInterface.HookHandle>
    ): List<XposedInterface.HookHandle> {
        oldHooks.forEach { it.unhook() }
        hookHandles.clear()
        onAppLoaded(module, param)
        return hookHandles.toList()
    }

    private fun hookLyriconPipeline(
        module: XposedModule,
        classLoader: ClassLoader,
        bridge: DexKitBridge
    ) {
        val converter = SaltLyriconConverter.create(bridge, classLoader)
        hookLyriconConnectionGate(module, classLoader, bridge)
        hookRemotePlayerSetSong(module, classLoader, bridge, converter)
    }

    private fun hookLyriconConnectionGate(
        module: XposedModule,
        classLoader: ClassLoader,
        bridge: DexKitBridge
    ) {
        val providerImplData = findSingleClass(
            bridge,
            "Lyricon provider",
            ClassMatcher.create().usingEqStrings(REGISTER_PROVIDER_ACTION)
        )
        val providerImplClass = classLoader.loadClass(providerImplData.name)
        val providerIface = providerImplClass.interfaces.singleOrNull { iface ->
            iface.declaredMethods.any { it.name == "destroy" && it.parameterCount == 0 }
        } ?: error("Lyricon provider interface not found on ${providerImplData.name}")

        val bridgeData = findSingleClass(
            bridge,
            "Lyricon bridge",
            ClassMatcher.create().fields(
                FieldsMatcher.create().addForType(providerIface.name).matchType(MatchType.Contains)
            )
        )
        val bridgeClass = classLoader.loadClass(bridgeData.name)

        val voidMethods = bridgeData.methods.filter {
            !it.isConstructor && !it.isStaticInitializer && it.paramCount == 0 && it.returnTypeName == Void.TYPE.name
        }
        val resetLockData = voidMethods.single { it.invokes.isEmpty() }
        val registerData = voidMethods.single { method ->
            method.invokes.any { it.declaredClassName == providerIface.name && it.methodName == "getService" }
        }
        val onConnectedData = voidMethods.single { method ->
            method.descriptor != registerData.descriptor && method.invokes.any { it.descriptor == resetLockData.descriptor }
        }

        val registerMethod = registerData.getMethodInstance(classLoader).apply { isAccessible = true }
        val resetLockMethod = resetLockData.getMethodInstance(classLoader).apply { isAccessible = true }
        val onConnectedMethod = onConnectedData.getMethodInstance(classLoader).apply { isAccessible = true }

        module.deoptimize(registerMethod)
        hookHandles.add(module.hook(registerMethod).intercept { chain ->
            val result = chain.proceed()
            chain.thisObject?.let { target ->
                runCatching { onConnectedMethod.invoke(target) }
                    .onFailure { ModuleLog.e(TAG, "[SaltPlayer] ✗ onConnected invoke failed", it) }
            }
            result
        })

        // Keep upper-level flow active even if Lyricon Central is absent or disconnects.
        val listenerIface = providerImplClass.interfaces.firstOrNull { it != providerIface }
        val listenerType = listenerIface?.let { iface ->
            bridgeClass.declaredFields.firstOrNull { iface.isAssignableFrom(it.type) }?.type?.name
        }
        val listenerData = listenerType?.let(bridge::getClassData)
        val bridgeField = listenerData?.let {
            classLoader.loadClass(it.name).declaredFields.singleOrNull { f -> f.type == bridgeClass }
        }?.apply { isAccessible = true }

        var disconnectHooks = 0
        if (listenerData != null && bridgeField != null) {
            listenerData.methods.filter { method ->
                !method.isConstructor &&
                    method.invokes.any { it.descriptor == resetLockData.descriptor } &&
                    method.invokes.none { it.descriptor == onConnectedData.descriptor }
            }.forEach { methodData ->
                val method = methodData.getMethodInstance(classLoader).apply { isAccessible = true }
                module.deoptimize(method)
                hookHandles.add(module.hook(method).intercept { chain ->
                    chain.thisObject?.let { listener ->
                        runCatching { bridgeField.get(listener)?.let { resetLockMethod.invoke(it) } }
                            .onFailure { ModuleLog.w(TAG, "[SaltPlayer] ✗ resetLock invoke failed", it) }
                    }
                    null
                })
                disconnectHooks++
            }
        }

        ModuleLog.i(
            TAG,
            "[SaltPlayer] ✓ Hooked Lyricon bridge: ${bridgeClass.name}#${registerMethod.name} " +
                "(onConnected=${onConnectedMethod.name}, disconnects=$disconnectHooks)"
        )
    }

    private fun hookRemotePlayerSetSong(
        module: XposedModule,
        classLoader: ClassLoader,
        bridge: DexKitBridge,
        converter: SaltLyriconConverter
    ) {
        val remotePlayerData = findSingleClass(
            bridge,
            "Lyricon RemotePlayer",
            ClassMatcher.create().usingEqStrings(REMOTE_PLAYER_DESCRIPTOR).fields(
                FieldsMatcher.create().addForType(SharedMemory::class.java.name).matchType(MatchType.Contains)
            )
        )
        val remotePlayerClass = classLoader.loadClass(remotePlayerData.name)
        val setSongMethod = remotePlayerClass.declaredMethods.singleOrNull {
            it.parameterTypes.size == 1 && it.parameterTypes[0] == converter.songClass
        } ?: error("Lyricon RemotePlayer.setSong not found on ${remotePlayerData.name}")
        setSongMethod.isAccessible = true

        module.deoptimize(setSongMethod)
        hookHandles.add(module.hook(setSongMethod).intercept { chain ->
            chain.getArg(0)?.let { songArg ->
                runCatching { converter.decode(songArg) }
                    .onSuccess { decoded -> decoded?.let(::onLyriconSongCaptured) }
                    .onFailure { ModuleLog.w(TAG, "[SaltPlayer] Lyricon song decode failed", it) }
            }
            chain.proceed()
        })
        ModuleLog.i(TAG, "[SaltPlayer] ✓ Hooked Lyricon setSong: ${remotePlayerClass.name}#${setSongMethod.name}")
    }

    private fun findSingleClass(
        bridge: DexKitBridge,
        label: String,
        matcher: ClassMatcher
    ): ClassData {
        val matches = bridge.findClass(
            FindClass.create().searchPackages(*SEARCH_PACKAGES).matcher(matcher)
        ).ifEmpty {
            bridge.findClass(FindClass.create().matcher(matcher))
        }
        return matches.singleOrNull()
            ?: error("$label match count=${matches.size}: ${matches.map { it.name }}")
    }

    private fun onLyriconSongCaptured(decoded: SaltLyriconConverter.DecodedSong) {
        val current = currentSong.get()
        if (current == null || current.id != decoded.id) {
            currentSong.set(SaltTrackIdentity(decoded.id, decoded.title, decoded.artist, album = ""))
        }

        val result = decoded.result ?: return
        val prepared = result.prepare()
        lyricCache[decoded.id] = prepared
        val album = currentSong.get()?.takeIf { it.id == decoded.id }?.album.orEmpty()
        fileCache?.write(
            decoded.id,
            LyricCacheEntry(
                result = prepared,
                songName = decoded.title,
                artist = decoded.artist,
                album = album,
                songId = decoded.id
            )
        )
        refreshMediaSession()
    }

    private fun hookCurrentSong(module: XposedModule, classLoader: ClassLoader) {
        val controllerClass = classLoader.loadClass("com.salt.music.service.MusicController")
        val songClass = classLoader.loadClass("com.salt.music.data.entry.Song")
        val primitiveLong = Long::class.javaPrimitiveType
        val boxedLong = Long::class.javaObjectType
        val primitiveBoolean = Boolean::class.javaPrimitiveType
        val method = controllerClass.declaredMethods.firstOrNull { candidate ->
            val p = candidate.parameterTypes
            candidate.returnType == Void.TYPE &&
                p.size >= 4 &&
                p[0] == songClass &&
                p[1] == primitiveLong &&
                p[2] == primitiveLong &&
                p[3] == boxedLong &&
                (p.size == 4 || (p.size == 5 && p[4] == primitiveBoolean))
        } ?: error("Current Song transition method not found")

        module.deoptimize(method)
        hookHandles.add(module.hook(method).intercept { chain ->
            val identity = chain.getArg(0)?.let(::readSongIdentity)
            if (identity != null) {
                val previous = currentSong.getAndSet(identity)
                if (previous?.id != identity.id || previous.album != identity.album) {
                    fileCache?.read(identity.id)?.let { lyricCache[identity.id] = it.result }
                    refreshMediaSession()
                }
            }
            chain.proceed()
        })
        ModuleLog.i(TAG, "[SaltPlayer] ✓ Hooked current Song transition: ${method.name}")
    }

    private fun readSongIdentity(song: Any): SaltTrackIdentity? {
        val id = invokeSongString(song, "getId")?.takeIf { it.isNotEmpty() } ?: return null
        return SaltTrackIdentity(
            id = id,
            title = invokeSongString(song, "getTitle").orEmpty(),
            artist = invokeSongString(song, "getArtist").orEmpty(),
            album = invokeSongString(song, "getAlbum").orEmpty()
        )
    }

    private fun invokeSongString(song: Any, methodName: String): String? =
        runCatching { song.javaClass.getMethod(methodName).invoke(song) as? String }.getOrNull()

    /**
     * Publish only through the active Salt MediaSession that matches the current track.
     *
     * Salt's car/Bluetooth lyric relay can rewrite TITLE and ARTIST. Hooking every metadata
     * Builder or compat object would let those transient relay values become the public track
     * identity, so this provider observes the native session boundary instead.
     */
    private fun hookMediaSession(module: XposedModule, classLoader: ClassLoader) {
        try {
            val sessionClass = Class.forName("android.media.session.MediaSession", false, classLoader)

            sessionClass.declaredConstructors.forEach { constructor ->
                hookHandles.add(module.hook(constructor).intercept { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? MediaSession)?.let(mediaSessions::onConstructed)
                    result
                })
            }

            val setMetadataMethod = sessionClass.getDeclaredMethod("setMetadata", MediaMetadata::class.java)
            module.deoptimize(setMetadataMethod)
            hookHandles.add(module.hook(setMetadataMethod).intercept { chain ->
                val session = chain.thisObject as? MediaSession
                val metadata = chain.getArg(0) as? MediaMetadata
                val moduleWrite = mediaSessions.isModuleWrite()

                if (!moduleWrite && session != null) {
                    mediaSessions.onHostMetadata(session, metadata?.let(::resolveMetadataIdentity)?.track, metadata)
                }

                val result = chain.proceed()
                if (!moduleWrite && session != null && metadata != null) publishCurrentSession(session)
                result
            })
            ModuleLog.i(TAG, "[Hook] ✓ MediaSession.setMetadata()")

            val setPlaybackStateMethod = sessionClass.getDeclaredMethod("setPlaybackState", PlaybackState::class.java)
            module.deoptimize(setPlaybackStateMethod)
            hookHandles.add(module.hook(setPlaybackStateMethod).intercept { chain ->
                val session = chain.thisObject as? MediaSession
                val moduleWrite = mediaSessions.isModuleWrite()
                val result = chain.proceed()

                if (!moduleWrite && session != null) {
                    val state = (chain.getArg(0) as? PlaybackState)?.state ?: PlaybackState.STATE_NONE
                    val previousState = mediaSessions.onPlaybackState(session, state)
                    if (!SaltMediaSessionRegistry.isPlaybackStateValid(previousState) &&
                        SaltMediaSessionRegistry.isPlaybackStateValid(state)
                    ) {
                        publishCurrentSession(session)
                    }
                }
                result
            })

            val setActiveMethod = sessionClass.getDeclaredMethod("setActive", Boolean::class.javaPrimitiveType)
            module.deoptimize(setActiveMethod)
            hookHandles.add(module.hook(setActiveMethod).intercept { chain ->
                val session = chain.thisObject as? MediaSession
                val moduleWrite = mediaSessions.isModuleWrite()
                val result = chain.proceed()

                if (!moduleWrite && session != null) {
                    val active = chain.getArg(0) as? Boolean ?: false
                    mediaSessions.onActive(session, active)
                    if (active) publishCurrentSession(session)
                }
                result
            })

            val releaseMethod = sessionClass.getDeclaredMethod("release")
            module.deoptimize(releaseMethod)
            hookHandles.add(module.hook(releaseMethod).intercept { chain ->
                if (!mediaSessions.isModuleWrite()) {
                    (chain.thisObject as? MediaSession)?.let(mediaSessions::onReleased)
                }
                chain.proceed()
            })
            ModuleLog.i(TAG, "[Hook] ✓ MediaSession lifecycle")
        } catch (t: Throwable) {
            ModuleLog.e(TAG, "[Hook] ✗ MediaSession lifecycle", t)
        }
    }

    private fun refreshMediaSession() {
        val identity = currentSong.get() ?: return
        val session = mediaSessions.selectUnique(identity) ?: return
        publishCurrentSession(session)
    }

    private fun publishCurrentSession(session: MediaSession) {
        if (mediaSessions.isModuleWrite()) return
        val metadata = mediaSessions.hostMetadata(session) ?: return
        val identity = resolveStableIdentity(resolveMetadataIdentity(metadata)) ?: return
        if (mediaSessions.selectUnique(identity) !== session) return

        try {
            val builder = MediaMetadata.Builder(metadata)
            if (!injectLyricInfo(builderBundle(builder))) return

            val patchedMetadata = builder.build()
            if (patchedMetadata.getString(LYRIC_INFO_KEY) == metadata.getString(LYRIC_INFO_KEY)) {
                mediaSessions.onHostMetadata(session, resolveMetadataIdentity(metadata)?.track, metadata)
                return
            }

            mediaSessions.withModuleWrite { session.setMetadata(patchedMetadata) }
            mediaSessions.onHostMetadata(session, resolveMetadataIdentity(patchedMetadata)?.track, patchedMetadata)
        } catch (t: Throwable) {
            ModuleLog.w(TAG, "[SaltPlayer] ✗ MediaSession metadata publish failed", t)
        }
    }

    private fun injectLyricInfo(bundle: Bundle): Boolean {
        val identity = resolveStableIdentity(resolveMetadataIdentity(bundle)) ?: return false
        val songKey = identity.id

        if (!lyricCache.containsKey(songKey)) {
            fileCache?.read(songKey)?.let { lyricCache[songKey] = it.result }
        }

        val result = lyricCache[songKey]
        val json = if (result == null) {
            LyricInfoSerializer.encodePending(
                songName = identity.title,
                artist = identity.artist,
                songId = identity.id,
                album = identity.album,
                identity = identity.id
            )
        } else {
            LyricInfoSerializer.encode(
                songName = identity.title,
                artist = identity.artist,
                songId = identity.id,
                album = identity.album,
                result = result,
                identity = identity.id
            )
        } ?: return false

        if (bundle.getString(LYRIC_INFO_KEY) == json) return false
        bundle.putString(LYRIC_INFO_KEY, json)
        return true
    }

    private fun resolveStableIdentity(metadata: ResolvedMetadata?): SaltTrackIdentity? {
        val currentIdentity = currentSong.get()
        if (metadata == null) return currentIdentity
        if (currentIdentity == null) return metadata.track.takeUnless { metadata.relay }

        if (!SaltTrackIdentityPolicy.isSameTrack(currentIdentity, metadata.track)) {
            return metadata.track.takeUnless { metadata.relay }
        }
        return if (currentIdentity.album.isNotBlank() || metadata.relay) {
            currentIdentity
        } else {
            currentIdentity.copy(album = metadata.track.album)
        }
    }

    private fun resolveMetadataIdentity(bundle: Bundle): ResolvedMetadata? = resolveMetadataIdentity(
        mediaId = bundle.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
        title = bundle.getString(MediaMetadata.METADATA_KEY_TITLE),
        artist = bundle.getString(MediaMetadata.METADATA_KEY_ARTIST),
        displayTitle = bundle.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
        displaySubtitle = bundle.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
        album = bundle.getString(MediaMetadata.METADATA_KEY_ALBUM),
        duration = bundle.getLong(MediaMetadata.METADATA_KEY_DURATION)
    )

    private fun resolveMetadataIdentity(metadata: MediaMetadata): ResolvedMetadata? = resolveMetadataIdentity(
        mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID),
        title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
        artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST),
        displayTitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
        displaySubtitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
        album = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM),
        duration = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
    )

    private fun resolveMetadataIdentity(
        mediaId: String?,
        title: String?,
        artist: String?,
        displayTitle: String?,
        displaySubtitle: String?,
        album: String?,
        duration: Long
    ): ResolvedMetadata? {
        val resolved = SaltBluetoothLyricRelayPolicy.resolveFields(
            mediaId = mediaId,
            title = title,
            artist = artist,
            displayTitle = displayTitle,
            displaySubtitle = displaySubtitle,
            album = album
        ) ?: return null
        val fallbackKey = "meta:${resolved.title}|${resolved.artist}|$duration".hashCode().toString()
        return ResolvedMetadata(
            track = SaltTrackIdentity(
                id = resolved.mediaId ?: fallbackKey,
                title = resolved.title,
                artist = resolved.artist,
                album = resolved.album
            ),
            relay = resolved.relay
        )
    }

    private fun builderBundle(builder: Any): Bundle {
        val field = builder.javaClass.getDeclaredField("mBundle").apply { isAccessible = true }
        return field.get(builder) as Bundle
    }

    override fun onDestroy() {
        lyricCache.clear()
        fileCache = null
        currentSong.set(null)
        hookHandles.clear()
        mediaSessions.clear()
    }
}
