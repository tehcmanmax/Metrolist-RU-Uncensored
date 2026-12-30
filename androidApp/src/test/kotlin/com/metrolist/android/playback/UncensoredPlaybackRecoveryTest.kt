package com.metrolist.android.playback

import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.PlaybackFailureCategory
import com.metrolist.shared.playback.PlaybackRecoveryAction
import com.metrolist.shared.playback.PlaybackRecoveryBudget
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.StreamResolver
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

class UncensoredPlaybackRecoveryTest {
    private class RecordingStreamResolver : StreamResolver {
        var lastKeepCanonicalMedia: Boolean? = null

        private fun resourceFor(
            videoId: String,
            keepCanonicalMedia: Boolean,
        ): PlaybackResource =
            PlaybackResource(
                videoId = videoId,
                url = if (keepCanonicalMedia) "https://audio.example/$videoId.m4a" else "https://audio.example/mv_$videoId.m4a",
                headers = emptyMap(),
                loudnessDb = null,
                expiresAt = null,
                contentLengthBytes = 1024L,
                mimeType = "audio/mp4",
                clientName = "TEST",
                profileId = "TEST",
                musicVideoId = if (keepCanonicalMedia) null else "mv_$videoId",
                isUncensoredAudio = !keepCanonicalMedia,
            )

        override suspend fun resolve(
            videoId: String,
            hints: ContentHints,
            audioQuality: AudioQuality,
            sourceSong: SongItem?,
            keepCanonicalMedia: Boolean,
        ): PlaybackResource {
            lastKeepCanonicalMedia = keepCanonicalMedia
            return resourceFor(videoId, keepCanonicalMedia)
        }

        override suspend fun refresh(
            videoId: String,
            hints: ContentHints,
            audioQuality: AudioQuality,
            sourceSong: SongItem?,
            keepCanonicalMedia: Boolean,
        ): PlaybackResource {
            lastKeepCanonicalMedia = keepCanonicalMedia
            return resourceFor(videoId, keepCanonicalMedia)
        }

        override suspend fun resolveRemote(
            videoId: String,
            hints: ContentHints,
            audioQuality: AudioQuality,
            sourceSong: SongItem?,
            refresh: Boolean,
            excludedProfiles: Set<String>,
            keepCanonicalMedia: Boolean,
        ): PlaybackResource {
            lastKeepCanonicalMedia = keepCanonicalMedia
            return resourceFor(videoId, keepCanonicalMedia)
        }
    }

    @Test
    fun uncensoredPlaybackErrorFallsBackToCanonicalAlbumTrack() =
        runBlocking {
            val previousSettings = runCatching { Settings.shared }.getOrNull()
            Settings.replaceSharedForTest(Settings(MapSettings()))
            try {
                val resolver = RecordingStreamResolver()
                val uncensoredResource =
                    PlaybackResource(
                        videoId = "album_track_1",
                        url = "https://audio.example/mv_1.m4a",
                        headers = emptyMap(),
                        loudnessDb = null,
                        expiresAt = null,
                        contentLengthBytes = 1024L,
                        mimeType = "audio/mp4",
                        clientName = "TEST",
                        profileId = "TEST",
                        musicVideoId = "mv_1",
                        isUncensoredAudio = true,
                    )
                val song =
                    SongItem(
                        id = "album_track_1",
                        title = "Монетка",
                        artists = emptyList(),
                        thumbnail = "",
                        album = null,
                        isExplicit = true,
                    )

                val result =
                    recoverPlaybackResource(
                        streamResolver = resolver,
                        retryNetworkResource = false,
                        now = Instant.fromEpochMilliseconds(1_000L),
                        action = PlaybackRecoveryAction.RETRY_CLIENT,
                        currentResource = uncensoredResource,
                        videoId = song.id,
                        hints = ContentHints(),
                        sourceSong = song,
                        budget = PlaybackRecoveryBudget(requestsRemaining = 3, attemptsRemaining = 3, deadlineAtMs = 60_000L),
                    )

                assertNotNull(result.resource)
                assertEquals(true, resolver.lastKeepCanonicalMedia)
                assertFalse(result.resource!!.isUncensoredAudio)
            } finally {
                previousSettings?.let(Settings::replaceSharedForTest)
            }
        }

    @Test
    fun regularPlaybackErrorKeepsDefaultCanonicalPreference() =
        runBlocking {
            val previousSettings = runCatching { Settings.shared }.getOrNull()
            Settings.replaceSharedForTest(Settings(MapSettings()))
            try {
                val resolver = RecordingStreamResolver()
                val regularResource =
                    PlaybackResource(
                        videoId = "album_track_2",
                        url = "https://audio.example/album_track_2.m4a",
                        headers = emptyMap(),
                        loudnessDb = null,
                        expiresAt = null,
                        contentLengthBytes = 1024L,
                        mimeType = "audio/mp4",
                        clientName = "TEST",
                        profileId = "TEST",
                        isUncensoredAudio = false,
                    )
                val song =
                    SongItem(
                        id = "album_track_2",
                        title = "Track",
                        artists = emptyList(),
                        thumbnail = "",
                        album = null,
                        isExplicit = false,
                    )

                val result =
                    recoverPlaybackResource(
                        streamResolver = resolver,
                        retryNetworkResource = false,
                        now = Instant.fromEpochMilliseconds(1_000L),
                        action = PlaybackRecoveryAction.RETRY_CLIENT,
                        currentResource = regularResource,
                        videoId = song.id,
                        hints = ContentHints(),
                        sourceSong = song,
                        budget = PlaybackRecoveryBudget(requestsRemaining = 3, attemptsRemaining = 3, deadlineAtMs = 60_000L),
                    )

                assertNotNull(result.resource)
                assertEquals(false, resolver.lastKeepCanonicalMedia)
                assertTrue(result.resource!!.isUncensoredAudio)
            } finally {
                previousSettings?.let(Settings::replaceSharedForTest)
            }
        }

    @Test
    fun urlExpiredRefreshKeepsUncensoredAudio() =
        runBlocking {
            val previousSettings = runCatching { Settings.shared }.getOrNull()
            Settings.replaceSharedForTest(Settings(MapSettings()))
            try {
                val resolver = RecordingStreamResolver()
                val uncensoredResource =
                    PlaybackResource(
                        videoId = "album_track_3",
                        url = "https://audio.example/mv_3.m4a",
                        headers = emptyMap(),
                        loudnessDb = null,
                        expiresAt = null,
                        contentLengthBytes = 1024L,
                        mimeType = "audio/mp4",
                        clientName = "TEST",
                        profileId = "TEST",
                        musicVideoId = "mv_3",
                        isUncensoredAudio = true,
                    )
                val song =
                    SongItem(
                        id = "album_track_3",
                        title = "Монетка",
                        artists = emptyList(),
                        thumbnail = "",
                        album = null,
                        isExplicit = true,
                    )

                val result =
                    recoverPlaybackResource(
                        streamResolver = resolver,
                        retryNetworkResource = false,
                        now = Instant.fromEpochMilliseconds(1_000L),
                        action = PlaybackRecoveryAction.REFRESH_URL,
                        currentResource = uncensoredResource,
                        videoId = song.id,
                        hints = ContentHints(),
                        sourceSong = song,
                        budget = PlaybackRecoveryBudget(requestsRemaining = 3, attemptsRemaining = 3, deadlineAtMs = 60_000L),
                        category = PlaybackFailureCategory.URL_EXPIRED,
                    )

                assertNotNull(result.resource)
                assertEquals(false, resolver.lastKeepCanonicalMedia)
                assertTrue(result.resource!!.isUncensoredAudio)
                assertEquals("mv_album_track_3", result.resource!!.musicVideoId)
            } finally {
                previousSettings?.let(Settings::replaceSharedForTest)
            }
        }

    @Test
    fun networkInvalidationKeepsUncensoredAudioSource() =
        runBlocking {
            val previousSettings = runCatching { Settings.shared }.getOrNull()
            Settings.replaceSharedForTest(Settings(MapSettings()))
            try {
                val resolver = RecordingStreamResolver()
                val uncensoredResource =
                    PlaybackResource(
                        videoId = "album_track_4",
                        url = "https://audio.example/mv_album_track_4.m4a",
                        headers = emptyMap(),
                        loudnessDb = null,
                        expiresAt = null,
                        contentLengthBytes = 1024L,
                        mimeType = "audio/mp4",
                        clientName = "TEST",
                        profileId = "TEST",
                        musicVideoId = "mv_album_track_4",
                        isUncensoredAudio = true,
                    )
                val song =
                    SongItem(
                        id = "album_track_4",
                        title = "Монетка",
                        artists = emptyList(),
                        thumbnail = "",
                        album = null,
                        isExplicit = true,
                    )

                val result =
                    recoverPlaybackResource(
                        streamResolver = resolver,
                        retryNetworkResource = false,
                        now = Instant.fromEpochMilliseconds(1_000L),
                        action = PlaybackRecoveryAction.INVALIDATE_NETWORK,
                        currentResource = uncensoredResource,
                        videoId = song.id,
                        hints = ContentHints(),
                        sourceSong = song,
                        budget = PlaybackRecoveryBudget(requestsRemaining = 3, attemptsRemaining = 3, deadlineAtMs = 60_000L),
                        category = PlaybackFailureCategory.NETWORK,
                    )

                assertNotNull(result.resource)
                assertEquals(false, resolver.lastKeepCanonicalMedia)
                assertTrue(result.resource!!.isUncensoredAudio)
                assertEquals("mv_album_track_4", result.resource!!.musicVideoId)
            } finally {
                previousSettings?.let(Settings::replaceSharedForTest)
            }
        }
}
