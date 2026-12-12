package com.lidesheng.lyricinfo.providers.freemusic

import android.os.FileObserver
import com.lidesheng.lyricinfo.core.PreparedLyric
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/** Reads only the four plaintext files belonging to a confirmed numeric SongInfo ID. */
internal class FreeMusicCache(private val directory: File, private val changed: (String?) -> Unit) {
    private var observer: FileObserver? = null
    private var parentObserver: FileObserver? = null

    fun start() {
        if (observer == null && directory.isDirectory) {
            observer = object : FileObserver(directory, CLOSE_WRITE or MOVED_TO or DELETE_SELF or MOVE_SELF) {
                override fun onEvent(event: Int, path: String?) {
                    if (event and (DELETE_SELF or MOVE_SELF) != 0) { changed(null); return }
                    val name = path ?: return
                    val match = FILE.matchEntire(name) ?: return
                    changed(match.groupValues[1])
                }
            }.also { it.startWatching() }
        }
        if (parentObserver == null && directory.parentFile?.isDirectory == true) {
            parentObserver = object : FileObserver(directory.parentFile!!, CREATE or MOVED_TO) {
                override fun onEvent(event: Int, path: String?) { if (path == directory.name) changed(null) }
            }.also { it.startWatching() }
        }
    }

    fun read(songId: String): PreparedLyric? {
        if (!ID.matches(songId) || songId.toLongOrNull()?.let { it > 0 } != true) return null
        return FreeMusicCacheLyrics.parse(
            readFile(songId, "lrc"), readFile(songId, "qrc"),
            readFile(songId, "trans"), readFile(songId, "roma")
        )
    }

    private fun readFile(id: String, extension: String): String? = try {
        val file = File(directory, "$id.$extension")
        val size = file.length()
        val modified = file.lastModified()
        val canonical = file.canonicalFile
        if (size !in 1L..MAX_BYTES || canonical.parentFile != directory.canonicalFile || canonical.name != file.name) null else {
            val bytes = FileInputStream(file).use { input ->
                val output = ByteArrayOutputStream(size.toInt())
                val buffer = ByteArray(4096)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_BYTES) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            if (file.length() != size || file.lastModified() != modified) null else {
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            }
        }
    } catch (_: Exception) { null }

    fun close() {
        observer?.stopWatching(); observer = null
        parentObserver?.stopWatching(); parentObserver = null
    }

    private companion object {
        const val MAX_BYTES = 256 * 1024
        val ID = Regex("[1-9][0-9]{0,18}")
        val FILE = Regex("([1-9][0-9]{0,18})\\.(lrc|qrc|trans|roma)")
    }
}
