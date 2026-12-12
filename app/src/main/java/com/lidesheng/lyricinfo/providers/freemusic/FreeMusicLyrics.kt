package com.lidesheng.lyricinfo.providers.freemusic

import com.lidesheng.lyricinfo.core.LyricNormalizer
import com.lidesheng.lyricinfo.core.LyricResult
import com.lidesheng.lyricinfo.core.PreparedLyric
import com.lidesheng.lyricinfo.providers.qqmusic.QrcParser

internal data class FreeMusicId(val songId: String, val songMid: String) {
    companion object {
        fun from(songId: Any?, songMid: Any?): FreeMusicId? {
            val digits = when (songId) {
                null -> ""
                is String -> if (songId.length > 64) return null else songId.takeUnless { it.isBlank() }.orEmpty()
                is Byte, is Short, is Int, is Long -> songId.toString()
                else -> return null
            }
            if (!digits.all { it in '0'..'9' }) return null
            val id = if (digits.isEmpty()) "" else {
                val number = digits.toLongOrNull() ?: return null
                if (number == 0L) "" else number.toString()
            }
            if (songMid != null && songMid !is String) return null
            val mid = (songMid as String?).orEmpty()
            if (mid.length > 128) return null
            val key = mid.takeUnless { it.isBlank() || it.all { c -> c == '0' } || it.equals("null", ignoreCase = true) }.orEmpty()
            if (key.any { it.isWhitespace() || it.isISOControl() }) return null
            return if (id.isEmpty() && key.isEmpty()) null else FreeMusicId(id, key)
        }
    }

    /** A partial identity can confirm a shared key, never override a contradicting key. */
    fun matches(other: FreeMusicId): Boolean {
        val bothIds = songId.isNotEmpty() && other.songId.isNotEmpty()
        val bothMids = songMid.isNotEmpty() && other.songMid.isNotEmpty()
        return (bothIds || bothMids) && (!bothIds || songId == other.songId) && (!bothMids || songMid == other.songMid)
    }
}

/** Reads only the host's completed fetchAllLyric map. The line original is mandatory. */
internal object FreeMusicLyrics {
    private const val INPUT = 64 * 1024 // UTF-16 units per field, checked before trim/XML/regex
    private const val OUTPUT = 48 * 1024 // combined published lanes; leave Binder room for other metadata
    private const val ROWS = 256 // also bounds auxiliary alignment and repeated LRC stamps
    private const val LINE = 2048
    private const val CLOCK = """[0-9]{1,3}:[0-5][0-9](?:\.[0-9]{1,3})?"""
    private val stamp = Regex("""\[$CLOCK]""")
    private val inlineClock = Regex("""<$CLOCK>|\[$CLOCK]""")
    private val offset = Regex("""\[offset:\s*[+-]?[0-9]{1,9}\s*]""", RegexOption.IGNORE_CASE)
    private val header = Regex("""^\[([0-9]{1,8})\s*,\s*([0-9]{1,8})]""")
    private val word = Regex("""\(([0-9]{1,8})\s*,\s*([0-9]{1,8})\)""")
    private val leftoverTag = Regex("""[\[<]\s*[+-]?[0-9]|\(\s*[+-]?[0-9]+\s*,|</?[a-zA-Z][^<>]*>|\[[a-zA-Z]+:""")

    fun fromResponse(response: Any?): Pair<FreeMusicId, PreparedLyric>? {
        val map = response as? Map<*, *> ?: return null
        when (val ret = map["ret"]) {
            is Byte, is Short, is Int, is Long, is Float, is Double -> if ((ret as Number).toDouble() != 0.0) return null
            else -> return null
        }
        val data = map["data"] as? Map<*, *> ?: return null
        val id = FreeMusicId.from(data["songId"], data["songMid"]) ?: return null
        val original = lrc(data["lrcLyric"], OUTPUT) ?: return null
        val room = OUTPUT - original.length
        val enhanced = qrc(data["qrcLyric"])?.takeIf { it.length <= room }
        val remaining = room - enhanced.orEmpty().length
        val translation = lrc(data["transLyric"], remaining)
        val result = LyricResult(original, enhanced, translation).prepare()
        // Alignment may lengthen short time tags. Drop an oversized optional lane, not the original.
        return id to if (result.translation.orEmpty().length <= remaining) result else
            result.copy(source = result.source.copy(translation = null), translation = null)
    }

    private fun bounded(value: Any?) = (value as? String)?.takeIf { it.isNotEmpty() && it.length <= INPUT }
    private fun cleanText(s: String) = !leftoverTag.containsMatchIn(s) && s.none { it.isISOControl() && it != '\t' || it == '\uFFFD' }
    private fun hasText(s: String) = s.codePoints().anyMatch(Character::isLetterOrDigit)

    private fun lrc(value: Any?, budget: Int): String? {
        val text = bounded(value) ?: return null
        val out = StringBuilder()
        var rows = 0
        for ((i, raw) in text.lineSequence().withIndex()) {
            if (i >= ROWS * 4) return null
            if (raw.length > LINE) continue
            val line = LyricNormalizer.normalizeTimestamps(raw.trim().removePrefix("\uFEFF").trimStart())
            if (offset.matches(line)) {
                if (out.isNotEmpty() || line.length > budget) return null // never silently change the timeline
                out.append(line)
                continue
            }
            val tags = mutableListOf<String>()
            var cursor = 0
            while (true) {
                val tag = stamp.matchAt(line, cursor) ?: break
                tags += tag.value
                cursor = tag.range.last + 1
            }
            if (tags.isEmpty()) continue
            val body = inlineClock.replace(line.substring(cursor), "") // line lane never carries inline clocks
            if (!hasText(body) || !cleanText(body)) continue
            for (tag in tags) {
                val newline = if (out.isEmpty()) 0 else 1
                if (++rows > ROWS || out.length + newline + tag.length + body.length > budget) return null
                if (newline != 0) out.append('\n')
                out.append(tag).append(body)
            }
        }
        return out.toString().takeIf { rows != 0 }
    }

    private fun qrc(value: Any?): String? {
        val input = bounded(value)?.trim()?.removePrefix("\uFEFF")?.trimStart() ?: return null
        val text = if (input.startsWith('<')) {
            QrcParser.toRawQrc(input)?.takeUnless { it.startsWith('<') } ?: return null
        } else input
        val lines = mutableListOf<String>()
        for ((i, raw) in text.lineSequence().withIndex()) {
            if (i >= ROWS * 4) return null
            if (raw.length > LINE) continue
            val line = raw.trim()
            if (!validQrcLine(line)) continue
            if (lines.size >= ROWS) return null
            lines += line
        }
        return if (lines.isEmpty()) null else LyricNormalizer.normalize(lines.joinToString("\n"))?.rawLyric
    }

    // Plain QRC has postfix word clocks in absolute milliseconds. Never synthesize one from a line stamp.
    private fun validQrcLine(line: String): Boolean {
        val h = header.find(line) ?: return false
        var last = h.groupValues[1].toInt()
        val end = last + h.groupValues[2].toInt()
        if (end == last || end >= 60_000_000) return false // outside the three-digit LRC minute range
        var cursor = h.range.last + 1
        var hasWord = false
        for (w in word.findAll(line, cursor)) {
            val segment = line.substring(cursor, w.range.first)
            val time = w.groupValues[1].toInt()
            val duration = w.groupValues[2].toInt()
            if (segment.isEmpty() || !cleanText(segment) || time < last || duration == 0 || time + duration > end) return false
            hasWord = hasWord || hasText(segment)
            last = time
            cursor = w.range.last + 1
        }
        return hasWord && cursor == line.length
    }
}
