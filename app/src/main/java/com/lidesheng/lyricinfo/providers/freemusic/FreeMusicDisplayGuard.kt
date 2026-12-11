package com.lidesheng.lyricinfo.providers.freemusic

internal data class FreeMusicDisplay(val title: String, val artist: String, val durationMs: Long)

/** The host's notification has no song ID. Display fields can veto an SDK identity, never supply one. */
internal class FreeMusicDisplayGuard {
    private val seen = LinkedHashMap<FreeMusicDisplay, FreeMusicId?>()

    fun accepts(sdk: FreeMusicDisplay, id: FreeMusicId, title: String?, artist: String?, durationMs: Long): Boolean {
        if (sdk.title.isEmpty() || sdk.durationMs <= 0) return false
        if (sdk !in seen) {
            seen[sdk] = id
            if (seen.size > 32) seen.remove(seen.keys.first())
        } else {
            val previous = seen[sdk] ?: return false
            if (!previous.matches(id)) {
                seen[sdk] = null // Two different recordings are indistinguishable to this host.
                return false
            }
            // Keep both known keys when the SDK sends partial snapshots in different callbacks.
            seen[sdk] = FreeMusicId(id.songId.ifEmpty { previous.songId }, id.songMid.ifEmpty { previous.songMid })
        }
        // K can inherit the last duration when it receives 0. Check the raw K argument instead.
        return sdk.title == title?.trim() && sdk.artist == artist.orEmpty().trim() && sdk.durationMs == durationMs
    }
}
