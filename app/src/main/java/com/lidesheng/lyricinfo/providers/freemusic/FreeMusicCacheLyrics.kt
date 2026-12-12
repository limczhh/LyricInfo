package com.lidesheng.lyricinfo.providers.freemusic

import com.lidesheng.lyricinfo.core.LyricNormalizer
import com.lidesheng.lyricinfo.core.PreparedLyric

/** Format-only adapter for this host's plaintext lyric cache; identity belongs to the caller. */
internal object FreeMusicCacheLyrics {
    private const val INPUT = 64 * 1024 // UTF-16 units, before trimming or extracting
    private const val OUTPUT = 48 * 1024
    private const val ROWS = 256
    private const val LINE = 2048
    private val contentStart = Regex("""<Lyric_1\b[^<>]{0,1024}?\bLyricContent\s*=\s*(["'])""", RegexOption.IGNORE_CASE)
    // LyricContent is the final attribute in this host's single-lane envelope. Inner quotes are text.
    private val contentEnd = Regex(
        """(["'])\s*(?:/>|>\s*</Lyric_1>)\s*(?:</LyricInfo>\s*)?(?:</QrcInfos>\s*)?$""",
        RegexOption.IGNORE_CASE
    )
    private val entity = Regex("""&(quot|apos|amp|lt|gt|#[0-9]{1,7}|#x[0-9a-fA-F]{1,6});""")
    private val header = Regex("""^\[([0-9]{1,8})\s*,\s*([0-9]{1,8})]""")
    private val word = Regex("""\(([0-9]{1,8})\s*,\s*([0-9]{1,8})\)""")

    fun parse(lrc: String?, qrc: String?, translation: String?, roma: String?): PreparedLyric? {
        val cached = plaintext(qrc)
        val words = cached?.let(::qrcRows)
        val translated = line(plaintext(translation))
        val primary = prepare(line(plaintext(lrc)), words, translated)
            ?: prepare(words?.let { LyricNormalizer.normalize(it)?.lyric } ?: cached, words, translated)
            ?: return null // auxiliary lanes never establish an original
        val romanized = prepare(line(plaintext(roma)), null, null)?.lyric ?: return primary
        val combined = primary.source.copy(roma = romanized).prepare()
        val size = combined.lyric.length + combined.rawLyric.orEmpty().length +
            combined.translation.orEmpty().length + combined.roma.orEmpty().length
        return if (size <= OUTPUT && combined.roma != null) combined else primary
    }

    private fun prepare(lrc: String?, qrc: String?, translation: String?): PreparedLyric? =
        FreeMusicLyrics.fromResponse(mapOf("ret" to 0, "data" to mapOf(
            "songId" to "1", "lrcLyric" to lrc, "qrcLyric" to qrc, "transLyric" to translation
        )))?.second

    private fun line(text: String?): String? {
        if (text == null) return null
        val rows = qrcRows(text) ?: return text // ordinary LRC is validated without inventing timestamps
        return LyricNormalizer.normalize(rows)?.lyric
    }

    private fun plaintext(value: String?): String? {
        if (value == null || value.length > INPUT) return null
        val text = value.trim().removePrefix("\uFEFF").trimStart()
        if (text.isEmpty()) return null
        if (!text.startsWith('<')) return text
        if (text.contains("<!DOCTYPE", true) || text.contains("<!ENTITY", true)) return null
        val start = contentStart.find(text) ?: return null
        val end = contentEnd.find(text, start.range.last + 1) ?: return null
        if (start.groupValues[1] != end.groupValues[1]) return null
        // Deliberately no XML parser, DTD handling, decryption, or recursive entity expansion.
        return entity.replace(text.substring(start.range.last + 1, end.range.first)) { match ->
            when (val name = match.groupValues[1]) {
                "quot" -> "\""
                "apos" -> "'"
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                else -> {
                    val cp = if (name.startsWith("#x")) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
                    if (cp == null || !Character.isValidCodePoint(cp) || cp in 0xD800..0xDFFF) match.value
                    else String(Character.toChars(cp))
                }
            }
        }
    }

    /** Only complete, bounded QRC rows reach the normalizer: its untimed JSON-credit fallback is not used. */
    private fun qrcRows(text: String): String? {
        val rows = mutableListOf<String>()
        for ((i, raw) in text.lineSequence().withIndex()) {
            if (i >= ROWS * 4) return null
            if (raw.length > LINE) continue
            val row = raw.trim().removePrefix("\uFEFF")
            val h = header.find(row) ?: continue
            var last = h.groupValues[1].toInt()
            val end = last + h.groupValues[2].toInt()
            if (end <= last || end >= 60_000_000) continue
            val begin = h.range.last + 1
            var cursor = begin
            var valid = true
            for (w in word.findAll(row, begin)) {
                val time = w.groupValues[1].toInt()
                val duration = w.groupValues[2].toInt()
                if (w.range.first == cursor || time < last || duration == 0 || time + duration > end) {
                    valid = false
                    break
                }
                cursor = w.range.last + 1
                last = time // absolute song milliseconds, never line-relative offsets
            }
            if (!valid || cursor == begin || cursor != row.length) continue
            if (rows.size >= ROWS) return null
            rows += row
        }
        return rows.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }
}
