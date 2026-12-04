package com.lidesheng.lyricinfo.providers.saltplayer

internal data class SaltTrackIdentity(
    val id: String,
    val title: String,
    val artist: String,
    val album: String
)

internal object SaltTrackIdentityPolicy {
    fun isSameTrack(first: SaltTrackIdentity?, second: SaltTrackIdentity?): Boolean {
        if (first == null || second == null) return false

        if (first.id.isNotBlank() && first.id == second.id) return true

        if (first.title.isBlank() || second.title.isBlank() ||
            !sameText(first.title, second.title)
        ) return false

        return first.artist.isBlank() || second.artist.isBlank() ||
            sameText(first.artist, second.artist)
    }

    private fun sameText(first: String, second: String): Boolean =
        first.replace(Regex("\\s+"), " ").trim()
            .equals(second.replace(Regex("\\s+"), " ").trim(), ignoreCase = true)
}
