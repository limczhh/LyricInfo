package com.lidesheng.lyricinfo.providers.bodian

import android.media.MediaMetadata
import android.os.Bundle
import com.lidesheng.lyricinfo.core.BaseLyricProvider
import com.lidesheng.lyricinfo.core.LyricNormalizer
import com.lidesheng.lyricinfo.core.LyricResult
import com.lidesheng.lyricinfo.core.ModuleLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Locale

class BodianProvider : BaseLyricProvider() {

    companion object {
        private const val TAG = "LyricInfo"
        private const val PACKAGE_NAME = "cn.wenyu.bodian"
        private const val CACHE_POLL_ATTEMPTS = 4
        private const val CACHE_POLL_DELAY_MS = 500L

        private val KUWO_KEY_REGEX = Regex("""\[kuwo:\s*([0-7]+)\s*]""", RegexOption.IGNORE_CASE)
        private val LINE_REGEX = Regex("""^\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?](.*)$""")
        private val WORD_TAG_REGEX = Regex("""<(-?\d+),(-?\d+)(?:,-?\d+)?>([^<]*)""")
    }

    override val packageName = PACKAGE_NAME

    private val bodianHookHandles = mutableListOf<XposedInterface.HookHandle>()
    private var lyricCacheDir: File? = null

    override fun onAppLoaded(module: XposedModule, param: PackageLoadedParam) {
        lyricCacheDir = File(param.applicationInfo.dataDir, "cache/lyric")
        super.onAppLoaded(module, param)
        hookCompatMetadata(module, param.defaultClassLoader)
    }

    override fun replaceHooks(
        module: XposedModule,
        param: PackageLoadedParam,
        oldHooks: List<XposedInterface.HookHandle>
    ): List<XposedInterface.HookHandle> {
        lyricCacheDir = File(param.applicationInfo.dataDir, "cache/lyric")
        bodianHookHandles.forEach { it.unhook() }
        bodianHookHandles.clear()
        val baseHandles = super.replaceHooks(module, param, oldHooks)
        hookCompatMetadata(module, param.defaultClassLoader)
        return baseHandles + bodianHookHandles
    }

    override fun fetchLyric(mediaId: String, title: String?, artist: String?): LyricResult? {
        val dir = lyricCacheDir ?: return null
        val file = waitForCacheFile(dir, mediaId) ?: return null
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            val main = parseKuwoLyric(text) ?: return null
            val roma = readCachedRoma(dir, mediaId)
            if (roma.isNullOrBlank()) main else main.copy(roma = roma)
        }.onFailure {
            ModuleLog.e(TAG, "[Bodian] Failed to parse lyric cache: ${file.name}", it)
        }.getOrNull()
    }

    private fun readCachedRoma(dir: File, mediaId: String): String? {
        val romaFile = sequenceOf("$mediaId.romax", "$mediaId.roma")
            .map { File(dir, it) }
            .firstOrNull { it.isFile && it.length() > 0L }
            ?: return null
        return runCatching {
            val text = romaFile.readText(Charsets.UTF_8)
            parseKuwoLyric(text)?.translation
        }.getOrNull()
    }

    private fun waitForCacheFile(dir: File, mediaId: String): File? {
        for (attempt in 0 until CACHE_POLL_ATTEMPTS) {
            findCacheFile(dir, mediaId)?.let { return it }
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

    private fun findCacheFile(dir: File, mediaId: String): File? {
        if (!dir.isDirectory) return null
        val candidates = arrayOf("$mediaId.lrcx", "$mediaId.lrc", "$mediaId-mv.lrc")
        return candidates.asSequence()
            .map { File(dir, it) }
            .firstOrNull { it.isFile && it.length() > 0L }
    }

    private fun parseKuwoLyric(rawText: String): LyricResult? {
        val text = rawText.trim()
        if (text.isEmpty()) return null

        val keyMatch = KUWO_KEY_REGEX.find(text)
        val kuwoKey = keyMatch?.groupValues?.getOrNull(1)?.toIntOrNull(8)
        val k1 = kuwoKey?.let { it / 10 }?.takeIf { it > 0 }
        val k2 = kuwoKey?.let { it % 10 }?.takeIf { it > 0 }

        if (k1 == null || k2 == null || !WORD_TAG_REGEX.containsMatchIn(text)) {
            return LyricNormalizer.normalize(text)
        }

        val lrcLines = mutableListOf<String>()
        val elrcLines = mutableListOf<String>()
        val translationLines = mutableListOf<String>()
        var lastOriginalPrefix: String? = null

        for (rawLine in text.lineSequence()) {
            val match = LINE_REGEX.matchEntire(rawLine.trim()) ?: continue
            val min = match.groupValues[1].toLongOrNull() ?: continue
            val sec = match.groupValues[2].toLongOrNull() ?: continue
            val fracRaw = match.groupValues[3]
            val ms = when (fracRaw.length) {
                0 -> 0L
                1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                else -> fracRaw.substring(0, 3).toLongOrNull() ?: 0L
            }
            val lineTimeMs = min * 60_000L + sec * 1_000L + ms
            val body = match.groupValues[4]
            val prefix = formatTimestamp(lineTimeMs, '[', ']')

            val wordMatches = WORD_TAG_REGEX.findAll(body).toList()
            if (wordMatches.isEmpty()) {
                val plain = body.trim()
                if (plain.isEmpty()) continue
                lastOriginalPrefix = prefix
                lrcLines += "$prefix$plain"
                elrcLines += "$prefix$plain"
                continue
            }

            // 酷我 LRCX 翻译行特征：所有逐字标签均为 <0,0>，且时间戳标的是下一句开始时间，
            // 实际归属紧邻的上一条原文行。
            val isTranslationRow = wordMatches.all {
                it.groupValues[1] == "0" && it.groupValues[2] == "0"
            }

            val plainBuilder = StringBuilder()
            val elrcBuilder = StringBuilder(prefix)
            for (wm in wordMatches) {
                val a = wm.groupValues[1].toLongOrNull() ?: continue
                val b = wm.groupValues[2].toLongOrNull() ?: continue
                val word = wm.groupValues[3]
                if (word.isEmpty()) continue
                plainBuilder.append(word)
                if (!isTranslationRow) {
                    val offsetMs = (a + b) / (2L * k1)
                    val wordTimeMs = (lineTimeMs + offsetMs).coerceAtLeast(0L)
                    elrcBuilder.append(formatTimestamp(wordTimeMs, '<', '>')).append(word)
                }
            }
            val plain = plainBuilder.toString().trim()
            if (plain.isEmpty()) continue

            if (isTranslationRow) {
                val targetPrefix = lastOriginalPrefix ?: prefix
                translationLines += "$targetPrefix$plain"
            } else {
                lastOriginalPrefix = prefix
                lrcLines += "$prefix$plain"
                elrcLines += elrcBuilder.toString()
            }
        }

        if (lrcLines.isEmpty()) return LyricNormalizer.normalize(text)
        return LyricResult(
            lyric = lrcLines.joinToString("\n"),
            rawLyric = elrcLines.joinToString("\n"),
            translation = translationLines.takeIf { it.isNotEmpty() }?.joinToString("\n")
        )
    }

    private fun formatTimestamp(timeMs: Long, open: Char, close: Char): String {
        val safe = timeMs.coerceAtLeast(0L)
        return String.format(
            Locale.ROOT,
            "%c%02d:%02d.%03d%c",
            open,
            safe / 60_000L,
            (safe % 60_000L) / 1_000L,
            safe % 1_000L,
            close
        )
    }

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
                    ModuleLog.e(TAG, "[Bodian] ✗ Inject Compat Builder", e)
                }
                chain.proceed()
            }
            bodianHookHandles.add(handle)
            ModuleLog.i(TAG, "[Bodian] ✓ Hooked MediaMetadataCompat.Builder.build()")
        } catch (e: Exception) {
            ModuleLog.e(TAG, "[Bodian] ✗ Hook Compat Builder", e)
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
                    ModuleLog.e(TAG, "[Bodian] ✗ Inject Compat Session", e)
                }
                chain.proceed()
            }
            bodianHookHandles.add(handle)
            ModuleLog.i(TAG, "[Bodian] ✓ Hooked MediaSessionCompat.setMetadata()")
            hookCompatSessionRelease(
                module,
                sessionClass,
                bodianHookHandles,
                TAG
            )
        } catch (e: Exception) {
            ModuleLog.e(TAG, "[Bodian] ✗ Hook Compat Session", e)
        }
    }

    override fun onDestroy() {
        bodianHookHandles.clear()
        lyricCacheDir = null
        super.onDestroy()
    }
}
