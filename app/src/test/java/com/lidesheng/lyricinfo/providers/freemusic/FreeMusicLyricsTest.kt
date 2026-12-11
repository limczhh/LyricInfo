package com.lidesheng.lyricinfo.providers.freemusic

import org.junit.Assert.*
import org.junit.Test

class FreeMusicLyricsTest {
    private val plain = "[00:01.20]纸云\n[00:03.4]北灯"
    private val qrc = "[1200,800]纸(1200,200)云(1450,400)\n[3400,450]北(3400,180)灯(3610,200)"

    private fun packet(lrc: Any? = plain, raw: Any? = null, trans: Any? = null,
                       id: Any? = "101", mid: Any? = "mid_A", ret: Any? = 0) = mapOf(
        "ret" to ret, "data" to mapOf("songId" to id, "songMid" to mid, "lrcLyric" to lrc,
            "qrcLyric" to raw, "transLyric" to trans, "lyricStartTimeMS" to 999)
    )

    @Test fun identitiesAreBoundedDecimalLongsOrOpaqueMids() {
        assertEquals(FreeMusicId("101", ""), FreeMusicId.from("000101", "0"))
        assertEquals(FreeMusicId("", "mid_A"), FreeMusicId.from(0L, "mid_A"))
        assertEquals(FreeMusicId(Long.MAX_VALUE.toString(), ""), FreeMusicId.from(Long.MAX_VALUE, null))
        for (id in listOf(null, "", "  ", 0, "000")) assertNull(FreeMusicId.from(id, "0"))
        for (id in listOf(-1, "+1", "-0", " 1 ", 1.0, "2e1", "1.0", "0xff", "１２", "not-an-id", "9223372036854775808")) {
            assertNull(FreeMusicId.from(id, "mid_A")) // do not silently ignore a malformed explicit key
        }
        assertNull(FreeMusicId.from(null, "mid_A".repeat(100)))
    }

    @Test fun lateResponsesNeedAtLeastOneSharedKeyAndNoConflict() {
        val active = FreeMusicId.from(101L, "mid_A")!!
        for ((id, mid, matches) in listOf(Triple("101", "mid_B", false), Triple(102, "mid_A", false),
            Triple(102, "mid_B", false), Triple("00101", "mid_A", true), Triple(null, "mid_A", true),
            Triple(101, null, true), Triple(0, "mid_a", false))) {
            val captured = FreeMusicLyrics.fromResponse(packet(id = id, mid = mid))!!.first
            assertEquals(matches, active.matches(captured))
            assertEquals(matches, captured.matches(active))
        }
        assertFalse(FreeMusicId.from("101", null)!!.matches(FreeMusicId.from(null, "101")!!))
    }

    @Test fun notificationNeedsMatchingDurationAndCannotIdentifyTwins() {
        val guard = FreeMusicDisplayGuard()
        val display = FreeMusicDisplay("纸城", "合成歌手", 180_000)
        val a = FreeMusicId("101", "first")
        val b = FreeMusicId("102", "second")
        fun allow(d: FreeMusicDisplay, key: FreeMusicId, ms: Long) = guard.accepts(d, key, display.title, display.artist, ms)
        assertTrue(allow(display, a, 180_000))
        assertFalse(allow(display, a, 0)) // K(0) would reuse a stale duration
        assertFalse(allow(display, a, 180_700)) // SDK has second precision; don't guess how it rounded
        val longer = display.copy(durationMs = 220_000)
        assertFalse(allow(longer, b, 180_000))
        assertFalse(allow(display, a, 220_000))
        assertTrue(allow(longer, b, 220_000))
        assertFalse(allow(display, b, 180_000)) // identical display signature, distinct IDs
        assertFalse(allow(display, a, 180_000))
    }

    @Test fun onlySuccessfulTypedHostMapsAreAccepted() {
        for (bad in listOf(null, "{}", mapOf("ret" to 0), mapOf("ret" to 0, "data" to ""),
            packet(lrc = listOf(plain)), packet(id = "0", mid = ""), packet(id = "abc"))) {
            assertNull(FreeMusicLyrics.fromResponse(bad))
        }
        for (ret in listOf(null, false, "0", -1, 4294967296L, 0.25f, Double.NaN)) {
            assertNull(FreeMusicLyrics.fromResponse(packet(ret = ret)))
        }
        for (ret in listOf(0, 0L, 0.0)) assertNotNull(FreeMusicLyrics.fromResponse(packet(ret = ret)))
    }

    @Test fun keepsTimedOriginalsAndRepeatedAnchorsAcrossLineEndings() {
        val mixed = "\uFEFF[ar:Synthetic]\r\n[offset:25]\r[00:01.25][00:02]纸云\ncomment\n" +
            "[00:60]bad\n[00:02][00:99]bad\n[00:04] // \n[00:05:625]北灯\r\n[00:07]<00:07>方<00:07.2>舟\n"
        val result = FreeMusicLyrics.fromResponse(packet(lrc = mixed, raw = "", trans = ""))!!.second
        assertEquals("[offset:25]\n[00:01.25]纸云\n[00:02]纸云\n[00:05.625]北灯\n[00:07]方舟", result.lyric)
        assertNull(result.rawLyric)
        assertNull(result.translation)
    }

    @Test fun unclockedMetadataBrokenRowsAndTranslationAreNeverAnOriginal() {
        for (invalid in listOf(null, "", "Not timed", "untimed [00:01.00]tail", "[ar:Synthetic]\n[offset:100]",
            "[00:00.000]  \n[00:60.1]noise", "[00:01]<00:01.500>", "[00:01][00:01.2x]noise",
            "[00:01]noise\u0000junk", "[00:01]<bad>markup</bad>")) {
            assertNull(FreeMusicLyrics.fromResponse(packet(lrc = invalid, raw = qrc, trans = "[00:01]译文")))
        }
    }

    @Test fun plainQrcAndXmlQrcStayInTheWordLaneAndTranslationStaysSeparate() {
        val xml = "<QrcInfos><Lyric_1 LyricContent=\"${qrc.replace("\n", "&#10;")}\"/></QrcInfos>"
        val trans = "[00:01.20]Paper cloud\nuntimed\n[00:03.4]North lamp"
        for (words in listOf(qrc, xml)) {
            val result = FreeMusicLyrics.fromResponse(packet(raw = words, trans = trans))!!.second
            assertEquals(plain, result.lyric)
            assertEquals("[00:01.200]<00:01.200>纸<00:01.450>云\n[00:03.400]<00:03.400>北<00:03.610>灯", result.rawLyric)
            assertEquals("[00:01.200]Paper cloud\n[00:03.400]North lamp", result.translation)
            assertNull(result.roma)
        }
    }

    @Test fun invalidOrUntimedAuxiliariesNeverHideTheOriginal() {
        for (bad in listOf(null, "", "AABBCCDD", "[1200,800]纸云", "[00:01.200]纸云", "[1200,800]纸(1200,500)云",
            "[1200,800]纸(1200,300)云(1150,200)", "[1200,800]纸(1200,801)", "[1200,800](1200,800)纸云")) {
            val result = FreeMusicLyrics.fromResponse(packet(raw = bad, trans = "raw\n[55:00]far away"))!!.second
            assertEquals(plain, result.lyric)
            assertNull(result.rawLyric)
            assertNull(result.translation)
        }
    }

    @Test fun capsInputRowsAndExpandedAndCombinedOutput() {
        val huge = "x".repeat(70_000)
        assertNull(FreeMusicLyrics.fromResponse(packet(lrc = "$plain\n$huge")))
        assertNull(FreeMusicLyrics.fromResponse(packet(lrc = "[00:01]row\n".repeat(257))))
        assertNull(FreeMusicLyrics.fromResponse(packet(lrc = "[00:01]".repeat(80) + "x".repeat(1000))))
        val small = FreeMusicLyrics.fromResponse(packet(raw = "$qrc\n$huge", trans = "$plain\n$huge"))!!.second
        assertEquals(plain, small.lyric)
        assertNull(small.rawLyric)
        assertNull(small.translation)
        val large = List(40) { "[00:01]" + "x".repeat(1000) }.joinToString("\n")
        val result = FreeMusicLyrics.fromResponse(packet(lrc = large, trans = large))!!.second
        assertEquals(large, result.lyric)
        assertNull(result.translation)
    }
}
