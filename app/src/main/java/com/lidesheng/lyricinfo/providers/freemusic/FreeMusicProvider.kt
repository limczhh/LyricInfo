package com.lidesheng.lyricinfo.providers.freemusic

import android.app.Application
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import com.lidesheng.lyricinfo.core.LyricInfoSerializer
import com.lidesheng.lyricinfo.core.LyricProvider
import com.lidesheng.lyricinfo.core.ModuleLog
import com.lidesheng.lyricinfo.core.PreparedLyric
import io.github.libxposed.api.XposedInterface.HookHandle
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** QQ Music Simple has its own Flutter host and does not publish QQ's song ID in MediaMetadata. */
internal class FreeMusicProvider : LyricProvider {
    override val packageName = "com.tencent.freemusic"
    private var bridge: Bridge? = null

    override fun onAppLoaded(module: XposedModule, param: PackageLoadedParam) {
        if (param.packageName != packageName || Application.getProcessName() != packageName) return
        try {
            bridge = Bridge(param.defaultClassLoader, File(param.applicationInfo.dataDir, "cache/lyric")).also { hooks ->
                try {
                    hooks.install(module)
                } catch (e: Throwable) {
                    hooks.close()
                    throw e
                }
            }
            ModuleLog.i(TAG, "[FreeMusic] Listening for player lyrics")
        } catch (e: ReflectiveOperationException) {
            ModuleLog.w(TAG, "[FreeMusic] Unsupported host signatures", e)
        } catch (e: LinkageError) {
            ModuleLog.w(TAG, "[FreeMusic] Host classes unavailable", e)
        } catch (e: RuntimeException) {
            ModuleLog.w(TAG, "[FreeMusic] Could not install provider", e)
        }
    }

    override fun replaceHooks(module: XposedModule, param: PackageLoadedParam, oldHooks: List<HookHandle>): List<HookHandle> {
        oldHooks.forEach { it.unhook() }
        onAppLoaded(module, param)
        return bridge?.handles?.toList().orEmpty()
    }

    override fun onDestroy() { bridge?.close(); bridge = null }

    private class Song(val id: FreeMusicId, val display: FreeMusicDisplay, val album: String) {
        val name get() = display.title
        val artist get() = display.artist
        fun matchesDisplay(meta: MediaMetadata): Boolean {
            val title = meta.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
            val by = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim().orEmpty()
            if (title.isEmpty() || meta.getLong(MediaMetadata.METADATA_KEY_DURATION) != display.durationMs) return false
            if (title == name && by == artist) return true
            // With Bluetooth lyrics enabled TITLE can be a line; it is never our source of lyrics or track identity.
            return if (artist.isEmpty()) by == name else by == "$name-$artist" || by == "$name - $artist"
        }

        fun json(result: PreparedLyric?): String? {
            val key = id.songId.ifEmpty { id.songMid }
            return if (result == null) LyricInfoSerializer.encodePending(name, artist, key, album, id.songMid)
            else LyricInfoSerializer.encode(name, artist, key, album, result, id.songMid)
        }
    }

    private class Bound(session: MediaSession, val song: Song) {
        val owner = WeakReference(session)
        var result: PreparedLyric? = null
        var json = song.json(null)
        var sent: String? = null
    }

    /** Resolve the 1.1.6 boundary as a unit. An incompatible build must keep playing normally. */
    private class Bridge(loader: ClassLoader, cacheDirectory: File) {
        private val host = loader.loadClass("cn.wenyu.bodian.HostMediaSession")
        private val plugin = loader.loadClass("com.tencent.qqmusic.edge_sdk.QqmusicEdgeSdkPlugin")
        private val model = "com.tencent.qqmusic.openapisdk.model."
        private val lyricResponse = plugin.getDeclaredMethod("M5", plugin, String::class.java, String::class.java, loader.loadClass(model + "Lyric"))
        private val sync = host.getDeclaredMethod("K", String::class.java, String::class.java, Long::class.javaPrimitiveType, String::class.java)
        private val compat = host.getDeclaredMethod("d")
        private val platform = compat.returnType.getMethod("getMediaSession")
        private val getPlayer = loader.loadClass("com.tencent.qqmusic.openapisdk.core.OpenApiSDK").getMethod("getPlayerApi")
        private val getSong = getPlayer.returnType.getMethod("getCurrentSongInfo")
        private val id = getSong.returnType.getMethod("getSongId")
        private val mid = getSong.returnType.getMethod("getSongMid")
        private val name = getSong.returnType.getMethod("getSongName")
        private val artist = getSong.returnType.getMethod("getSingerName")
        private val album = getSong.returnType.getMethod("getAlbumName")
        private val duration = getSong.returnType.getMethod("durationMs")
        private val publish = MediaSession::class.java.getMethod("setMetadata", MediaMetadata::class.java)

        val handles = mutableListOf<HookHandle>()
        private val handler = Handler(Looper.getMainLooper())
        private val worker = ThreadPoolExecutor(1, 1, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(4),
            { r -> Thread(r, "LyricInfo-FreeMusic").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy()
        ).apply { allowCoreThreadTimeOut(true) }
        private val warned = AtomicBoolean(false)
        @Volatile private var player = WeakReference<Any>(null)
        @Volatile private var closed = false
        // The host notification bridge and async lyric delivery rendezvous on the main looper.
        private val displays = FreeMusicDisplayGuard()
        private var bound: Bound? = null
        private class Notice(val session: MediaSession, val title: String?, val artist: String?, val durationMs: Long)
        private var notice: Notice? = null
        private val cache = FreeMusicCache(cacheDirectory) { id ->
            handler.post {
                if (!closed) {
                    if (id == null) cacheRestart()
                    bound?.takeIf { id == null || it.song.id.songId == id }?.let(::readCache)
                }
            }
        }
        private var lastWritten: String? = null
        private val recent = LinkedHashMap<FreeMusicId, PreparedLyric>()

        private fun hostSession(): MediaSession? = compat.invoke(null)?.let { platform.invoke(it) as? MediaSession }
        private fun currentSong(): Any? = player.get()?.let { getSong.invoke(it) }
        private fun identity(song: Any) = FreeMusicId.from(id.invoke(song), mid.invoke(song))
        private fun text(getter: Method, song: Any) = (getter.invoke(song) as? String).orEmpty().trim().take(512)

        private fun cacheRestart() { cache.close(); cache.start() }

        private fun readCache(b: Bound) {
            if (closed || b.song.id.songId.isEmpty()) return
            cache.start()
            worker.execute {
                val lyric = safely { cache.read(b.song.id.songId) }
                if (lyric != null) handler.post {
                    if (!closed && bound === b) safely { remember(b.song.id, lyric) }
                }
            }
        }

        private fun reconcile(n: Notice) {
            if (closed || notice !== n) return
            safely {
                if (hostSession() !== n.session || !n.session.isActive) return@safely
                val metadata = n.session.controller.metadata ?: return@safely
                val b = bind(n.title, n.artist, n.durationMs) ?: return@safely
                if (!b.song.matchesDisplay(metadata)) return@safely
                bound = b
                if (b.sent == null || metadata.getString(KEY) != payload(b)) n.session.setMetadata(metadata)
                readCache(b)
            }
        }

        private fun capture(response: Any?) {
            if (response != null && !closed) worker.execute {
                val parsed = safely { FreeMusicLyrics.fromResponse(response) }
                parsed?.let { (key, result) -> handler.post { if (!closed) safely { remember(key, result) } } }
            }
        }

        private fun hookFlutterResponse(module: XposedModule) {
            val loader = plugin.classLoader
            val call = loader.loadClass("io.flutter.plugin.common.MethodCall")
            val result = loader.loadClass("io.flutter.plugin.common.MethodChannel\$Result")
            val entry = plugin.getDeclaredMethod("onMethodCall", call, result)
            val methodName = call.getField("method")
            module.deoptimize(entry)
            handles += module.hook(entry).intercept { chain ->
                val kind = methodName.get(chain.getArg(0)) as? String
                val original = chain.getArg(1)
                if (kind != "fetchAllLyric" || original == null) chain.proceed() else {
                    val wrapped = Proxy.newProxyInstance(loader, arrayOf(result)) { _, method, args ->
                        if (method.name == "success") capture(args?.getOrNull(0))
                        try { method.invoke(original, *(args ?: emptyArray())) }
                        catch (e: InvocationTargetException) { throw e.targetException }
                    }
                    chain.proceed(arrayOf(chain.getArg(0), wrapped))
                }
            }
        }

        fun install(module: XposedModule) {
            // Observe the actual Flutter boundary as well; a synthetic helper is not guaranteed to run in ART.
            safely { hookFlutterResponse(module) }
            // Only observe a player the app has already obtained. Calling the SDK factory ourselves can initialize it.
            listOf(getPlayer, lyricResponse, sync, publish).forEach { module.deoptimize(it) }
            handles += module.hook(getPlayer).intercept { chain ->
                chain.proceed().also {
                    if (it != null && player.get() !== it) player = WeakReference(it)
                }
            }
            handles += module.hook(lyricResponse).intercept { chain ->
                chain.proceed().also { response ->
                    capture(response)
                }
            }
            handles += module.hook(sync).intercept { chain ->
                // In the same Flutter notification, a favorite-state update can republish the *previous* metadata before K.
                val n = if (onMain()) safely {
                    hostSession()?.let { Notice(it, chain.getArg(0) as? String, chain.getArg(1) as? String, chain.getArg(2) as Long) }
                } else null
                if (n != null) {
                    notice = n
                    bound = safely { bind(n.title, n.artist, n.durationMs) }
                }
                chain.proceed().also {
                    if (n != null) {
                        bound?.let(::readCache)
                        // The SDK can update its current SongInfo after the Flutter notification arrives.
                        for (delay in longArrayOf(0L, 150L, 450L, 1200L)) handler.postDelayed({ reconcile(n) }, delay)
                    }
                }
            }
            handles += module.hook(publish).intercept { chain ->
                val session = chain.thisObject as? MediaSession
                val meta = chain.getArg(0) as? MediaMetadata
                val replacement = if (onMain() && session != null) safely {
                    if (session !== hostSession()) null
                    else if (meta == null) { bound = null; notice = null; null }
                    else replaceMetadata(session, meta)
                } else null
                if (replacement == null) chain.proceed() else chain.proceed(arrayOf(replacement))
            }
        }

        private fun bind(title: String?, by: String?, hostMs: Long): Bound? {
            val session = hostSession() ?: return null
            val song = currentSong() ?: return null
            val key = identity(song) ?: return null
            val display = FreeMusicDisplay(text(name, song), text(artist, song), duration.invoke(song) as Long)
            if (!displays.accepts(display, key, title, by, hostMs)) return null
            val al = text(album, song)
            return bound?.takeIf { it.owner.get() === session && it.song.id == key && it.song.display == display && it.song.album == al }
                ?: Bound(session, Song(key, display, al))
        }

        private fun payload(b: Bound): String? {
            // If two keys conflict and the player supplies only a partial ID, don't guess between them.
            val result = recent[b.song.id] ?: recent.entries.singleOrNull { it.key.matches(b.song.id) }?.value
            if (result !== b.result) { b.json = b.song.json(result); b.result = result }
            return b.json
        }

        private fun replaceMetadata(session: MediaSession, meta: MediaMetadata): MediaMetadata? {
            val b = bound
            val previous = meta.getString(KEY)
            val valid = b != null && b.owner.get() === session && b.song.matchesDisplay(meta) &&
                currentSong()?.let(::identity)?.matches(b.song.id) == true
            if (!valid || b == null) {
                // Only clear a copied value that we wrote; leave unrelated metadata intact.
                return if (previous != null && previous == lastWritten) MediaMetadata.Builder(meta).putString(KEY, null).build() else null
            }
            val json = payload(b) ?: return null
            b.sent = json
            lastWritten = json
            return if (json == previous) null else MediaMetadata.Builder(meta).putString(KEY, json).build()
        }

        private fun remember(key: FreeMusicId, result: PreparedLyric) {
            recent.remove(key)
            recent[key] = result
            if (recent.size > 8) recent.remove(recent.keys.first())
            val b = bound ?: return
            val session = b.owner.get() ?: return
            val sent = b.sent ?: return
            if (!key.matches(b.song.id) || session !== hostSession() || !session.isActive || payload(b) == sent) return
            val meta = session.controller.metadata ?: return
            if (meta.getString(KEY) != sent || !b.song.matchesDisplay(meta) || currentSong()?.let(::identity)?.matches(b.song.id) != true) return
            // Re-enter the single guarded publish path, using the live metadata (not an earlier snapshot/cover).
            session.setMetadata(meta)
        }

        private inline fun <T> safely(block: () -> T): T? = try { block() } catch (e: Exception) {
            if (warned.compareAndSet(false, true)) ModuleLog.w(TAG, "[FreeMusic] Skipped incompatible host data (${e.javaClass.simpleName})")
            null
        }

        fun close() {
            closed = true
            handles.forEach { it.unhook() }; handles.clear()
            worker.shutdownNow()
            cache.close()
            handler.removeCallbacksAndMessages(null)
        }

        private fun onMain() = Looper.myLooper() === handler.looper
    }

    private companion object {
        const val TAG = "LyricInfo"
        const val KEY = "lyricInfo"
    }
}
