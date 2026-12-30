package com.metrolist.desktop.state.playback

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopPlaybackResourceSelectionTest {
    private val song =
        SongItem(
            id = "album_track_1",
            title = "Монетка",
            artists = emptyList(),
            thumbnail = "",
            album = null,
            isExplicit = true,
        )

    private fun resource(
        url: String,
        isUncensoredAudio: Boolean = false,
    ): PlaybackResource =
        PlaybackResource(
            videoId = song.id,
            url = url,
            headers = emptyMap(),
            loudnessDb = null,
            expiresAt = null,
            contentLengthBytes = 1024L,
            mimeType = "audio/mp4",
            clientName = "TEST",
            profileId = "TEST",
            isUncensoredAudio = isUncensoredAudio,
        )

    @Test
    fun onlineSynchronizedPlaybackSkipsStoredAudio() =
        runBlocking {
            var storedCalled = false
            var fetched = false
            val remote = resource("https://audio.example/canonical.m4a", isUncensoredAudio = false)

            val selected =
                selectDesktopPlaybackResource(
                    song = song,
                    showVideoViewer = false,
                    showVideoFullscreen = false,
                    synchronizedPlayback = true,
                    videoPlaybackEnabled = false,
                    forcedClientId = null,
                    showError = false,
                    networkConnected = true,
                    storedAudio = {
                        storedCalled = true
                        resource("file:///cached_uncensored.m4a", isUncensoredAudio = true)
                    },
                    fetchByHints = { _, _ ->
                        fetched = true
                        remote
                    },
                )

            assertFalse(storedCalled)
            assertTrue(fetched)
            assertEquals(remote, selected)
        }

    @Test
    fun offlineSynchronizedPlaybackStillUsesStoredAudio() =
        runBlocking {
            val cached = resource("file:///cached.m4a")
            var fetched = false

            val selected =
                selectDesktopPlaybackResource(
                    song = song,
                    showVideoViewer = false,
                    showVideoFullscreen = false,
                    synchronizedPlayback = true,
                    videoPlaybackEnabled = false,
                    forcedClientId = null,
                    showError = false,
                    networkConnected = false,
                    storedAudio = { cached },
                    fetchByHints = { _, _ ->
                        fetched = true
                        null
                    },
                )

            assertFalse(fetched)
            assertEquals(cached, selected)
        }
}
