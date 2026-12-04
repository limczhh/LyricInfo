package com.lidesheng.lyricinfo.providers.saltplayer

import com.lidesheng.lyricinfo.core.LyricResult
import com.lidesheng.lyricinfo.core.ModuleLog
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher
import org.luckypray.dexkit.result.ClassData
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * Resolves Salt Player's obfuscated Lyricon model classes and converts
 * `Song -> RichLyricLine -> LyricWord` into LyricInfo's LRC/eLRC `LyricResult`.
 */
internal class SaltLyriconConverter private constructor(
    val songClass: Class<*>,
    private val songIdField: Field,
    private val songNameField: Field,
    private val songArtistField: Field,
    private val songLyricsField: Field,
    private val lineBeginField: Field,
    private val lineTextField: Field,
    private val lineWordsField: Field,
    private val lineTranslationField: Field?,
    private val wordBeginField: Field?,
    private val wordTextField: Field?
) {

    data class DecodedSong(
        val id: String,
        val title: String,
        val artist: String,
        val result: LyricResult?
    )

    fun decode(songObj: Any): DecodedSong? {
        if (!songClass.isInstance(songObj)) return null
        val songId = (songIdField.get(songObj) as? String)?.trim().orEmpty()
        if (songId.isEmpty()) return null

        val lines = songLyricsField.get(songObj) as? List<*>
        return DecodedSong(
            id = songId,
            title = (songNameField.get(songObj) as? String)?.trim().orEmpty(),
            artist = (songArtistField.get(songObj) as? String)?.trim().orEmpty(),
            result = lines?.takeIf { it.isNotEmpty() }?.let(::convertLines)
        )
    }

    private fun convertLines(lines: List<*>): LyricResult? {
        val lrcLines = mutableListOf<String>()
        val elrcLines = mutableListOf<String>()
        val translationLines = mutableListOf<String>()
        var hasWordTiming = false

        for (lineObj in lines) {
            if (lineObj == null) continue
            val lrcPrefix = formatTimestamp(lineBeginField.getLong(lineObj), '[', ']')
            val text = (lineTextField.get(lineObj) as? String)?.trim().orEmpty()
            val words = lineWordsField.get(lineObj) as? List<*>

            val elrcLine = buildElrcLine(lrcPrefix, words)
            if (elrcLine != null) {
                hasWordTiming = true
                elrcLines += elrcLine
                val lineText = text.ifEmpty {
                    words.orEmpty().mapNotNull { it?.let(wordTextField!!::get) as? String }.joinToString("").trim()
                }
                if (lineText.isNotEmpty()) lrcLines += "$lrcPrefix$lineText"
            } else if (text.isNotEmpty()) {
                lrcLines += "$lrcPrefix$text"
                elrcLines += "$lrcPrefix$text"
            } else {
                continue
            }

            val translation = (lineTranslationField?.get(lineObj) as? String)?.trim().orEmpty()
            if (translation.isNotEmpty() && translation != "//" && comparable(translation) != comparable(text)) {
                translationLines += "$lrcPrefix$translation"
            }
        }

        if (lrcLines.isEmpty()) return null
        return LyricResult(
            lyric = lrcLines.joinToString("\n"),
            rawLyric = if (hasWordTiming) elrcLines.joinToString("\n") else null,
            translation = translationLines.takeIf { it.isNotEmpty() }?.joinToString("\n")
        )
    }

    private fun buildElrcLine(lrcPrefix: String, words: List<*>?): String? {
        if (words.isNullOrEmpty() || wordBeginField == null || wordTextField == null) return null
        val sb = StringBuilder(lrcPrefix)
        var hasWord = false
        for (wordObj in words) {
            if (wordObj == null) continue
            val wordText = wordTextField.get(wordObj) as? String ?: continue
            if (wordText.isEmpty()) continue
            sb.append(formatTimestamp(wordBeginField.getLong(wordObj), '<', '>')).append(wordText)
            hasWord = true
        }
        return if (hasWord) sb.toString() else null
    }

    companion object {
        private const val TAG = "LyricInfo"
        private val SEARCH_PACKAGES = arrayOf("androidx.obf", "androidx.media3", "io.github.proify")
        private val WHITESPACE = Regex("\\s+")

        fun create(bridge: DexKitBridge, classLoader: ClassLoader): SaltLyriconConverter {
            val songData = findModel(bridge, "Song", "Song(id=", ", metadata=null, lyrics=")
            val lineData = findModel(bridge, "RichLyricLine", "RichLyricLine(begin=", ", words=")
            val wordData = runCatching { findModel(bridge, "LyricWord", "LyricWord(begin=", ", text=") }.getOrNull()

            val songClass = classLoader.loadClass(songData.name)
            val lineClass = classLoader.loadClass(lineData.name)
            val wordClass = wordData?.let { classLoader.loadClass(it.name) }

            val songStrings = instanceFields(songData, songClass) { it == String::class.java }
            require(songStrings.size >= 3) { "Unexpected Lyricon Song fields: ${songStrings.map { it.name }}" }
            val songLyrics = instanceFields(songData, songClass) { List::class.java.isAssignableFrom(it) }
                .firstOrNull() ?: error("Lyricon Song lyrics field not found")

            val longType = Long::class.javaPrimitiveType!!
            val lineLongs = instanceFields(lineData, lineClass) { it == longType }
            val lineStrings = instanceFields(lineData, lineClass) { it == String::class.java }
            val lineWords = instanceFields(lineData, lineClass) { List::class.java.isAssignableFrom(it) }
            require(lineLongs.isNotEmpty() && lineStrings.isNotEmpty() && lineWords.isNotEmpty()) {
                "Unexpected Lyricon RichLyricLine fields on ${lineData.name}"
            }

            val wordLongs = wordData?.let { instanceFields(it, wordClass!!) { t -> t == longType } }.orEmpty()
            val wordStrings = wordData?.let { instanceFields(it, wordClass!!) { t -> t == String::class.java } }.orEmpty()

            return SaltLyriconConverter(
                songClass = songClass,
                songIdField = songStrings[0],
                songNameField = songStrings[1],
                songArtistField = songStrings[2],
                songLyricsField = songLyrics,
                lineBeginField = lineLongs[0],
                lineTextField = lineStrings[0],
                lineWordsField = lineWords[0],
                lineTranslationField = lineStrings.getOrNull(1),
                wordBeginField = wordLongs.firstOrNull(),
                wordTextField = wordStrings.firstOrNull()
            )
        }

        private fun findModel(bridge: DexKitBridge, label: String, vararg strings: String): ClassData {
            val matcher = ClassMatcher.create().usingEqStrings(*strings)
            val matches = bridge.findClass(
                FindClass.create().searchPackages(*SEARCH_PACKAGES).matcher(matcher)
            ).ifEmpty {
                bridge.findClass(FindClass.create().matcher(matcher))
            }
            val hit = matches.singleOrNull()
                ?: error("Lyricon $label match count=${matches.size}: ${matches.map { it.name }}")
            ModuleLog.i(TAG, "[SaltPlayer] Resolved Lyricon $label: ${hit.name}")
            return hit
        }

        private fun instanceFields(
            classData: ClassData,
            clazz: Class<*>,
            typePredicate: (Class<*>) -> Boolean
        ): List<Field> = classData.fields
            .filter { !Modifier.isStatic(it.modifiers) }
            .mapNotNull { runCatching { clazz.getDeclaredField(it.fieldName) }.getOrNull() }
            .filter { typePredicate(it.type) }
            .onEach { it.isAccessible = true }

        private fun formatTimestamp(timeMs: Long, open: Char, close: Char): String {
            val safe = timeMs.coerceAtLeast(0L)
            return String.format(Locale.ROOT, "%c%02d:%02d.%03d%c", open, safe / 60_000L, (safe % 60_000L) / 1_000L, safe % 1_000L, close)
        }

        private fun comparable(value: String): String =
            value.replace(WHITESPACE, " ").trim().lowercase(Locale.ROOT)
    }
}
