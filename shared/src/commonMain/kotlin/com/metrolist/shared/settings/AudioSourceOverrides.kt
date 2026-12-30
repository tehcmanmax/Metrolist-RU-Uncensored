package com.metrolist.shared.settings

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isPodcast
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object AudioSourceOverrides {
    const val ALBUM = ""
    const val MAX_ENTRIES = 5_000
    private val videoIdPattern = Regex("[A-Za-z0-9_-]{11}")

    fun isVideoId(value: String): Boolean = videoIdPattern.matches(value)

    fun deserialize(serialized: String): Map<String, String> =
        Json.decodeFromString<Map<String, String>>(serialized).also { sources ->
            require(
                sources.size <= MAX_ENTRIES &&
                    sources.all { (songId, source) ->
                        songId.isNotBlank() && source != songId && (source == ALBUM || isVideoId(source))
                    },
            ) { "Invalid audio source overrides map" }
        }

    fun deserializeOrEmpty(serialized: String): Map<String, String> =
        try {
            deserialize(serialized)
        } catch (_: Exception) {
            emptyMap()
        }

    fun get(songId: String): String? = Settings.shared.audioSourceOverrides[songId]

    fun set(
        songId: String,
        source: String,
    ) {
        require(songId.isNotBlank() && source != songId && (source == ALBUM || isVideoId(source))) {
            "Invalid audio source override"
        }
        val updated = Settings.shared.audioSourceOverrides + (songId to source)
        require(updated.size <= MAX_ENTRIES) { "Audio source override limit reached" }
        restore(updated)
    }

    fun clear(songId: String) {
        val current = Settings.shared.audioSourceOverrides
        if (songId !in current) return
        restore(current - songId)
    }

    fun restore(sources: Map<String, String>) {
        Settings.shared.audioSourceOverridesJson = Json.encodeToString(sources)
    }

    fun changedSongIds(
        previous: Map<String, String>,
        current: Map<String, String>,
    ): Set<String> = (previous.keys + current.keys).filterTo(mutableSetOf()) { previous[it] != current[it] }
}

fun SongItem.canChooseAudioSource(): Boolean = !isLocal && !isUploaded && !isPodcast && !id.startsWith("local_")
