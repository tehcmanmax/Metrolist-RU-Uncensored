package com.metrolist.shared.storage

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class StoredAudioProvenance(
    val sourceVideoId: String? = null,
    val isUncensoredAudio: Boolean = false,
    val fileSize: Long = 0L,
)

object AudioSourceProvenanceStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    private fun readMap(): MutableMap<String, StoredAudioProvenance> =
        runCatching {
            json.decodeFromString<Map<String, StoredAudioProvenance>>(Settings.shared.audioSourceProvenanceJson).toMutableMap()
        }.getOrElse { mutableMapOf() }

    private fun writeMap(entries: Map<String, StoredAudioProvenance>) {
        Settings.shared.audioSourceProvenanceJson = json.encodeToString(entries)
    }

    suspend fun get(
        songId: String,
        fileSize: Long,
    ): StoredAudioProvenance? =
        mutex.withLock {
            readMap()[songId]?.takeIf { it.fileSize == fileSize }
        }

    suspend fun record(
        songId: String,
        sourceVideoId: String?,
        isUncensoredAudio: Boolean,
        fileSize: Long,
    ) {
        if (songId.isBlank() || fileSize <= 0L) return
        mutex.withLock {
            val entries = readMap()
            entries[songId] =
                StoredAudioProvenance(
                    sourceVideoId = sourceVideoId,
                    isUncensoredAudio = isUncensoredAudio,
                    fileSize = fileSize,
                )
            writeMap(entries)
        }
    }

    suspend fun remove(songId: String) {
        if (songId.isBlank()) return
        mutex.withLock {
            val entries = readMap()
            if (entries.remove(songId) != null) writeMap(entries)
        }
    }

    fun matchesResource(
        provenance: StoredAudioProvenance?,
        resource: PlaybackResource,
    ): Boolean =
        if (resource.isUncensoredAudio) {
            provenance != null &&
                provenance.isUncensoredAudio &&
                provenance.sourceVideoId == resource.musicVideoId
        } else {
            provenance == null || !provenance.isUncensoredAudio
        }

    suspend fun shouldPromoteCachedSong(
        song: SongItem,
        fileSize: Long,
        uncensoredEnabled: Boolean,
        isConnected: Boolean,
        isRussianExplicit: suspend (SongItem) -> Boolean,
    ): Boolean {
        val provenance = get(song.id, fileSize)
        return if (uncensoredEnabled) {
            when {
                provenance?.isUncensoredAudio == true -> true
                !isConnected -> true
                else -> !isRussianExplicit(song)
            }
        } else {
            !(provenance?.isUncensoredAudio == true && isConnected)
        }
    }
}
