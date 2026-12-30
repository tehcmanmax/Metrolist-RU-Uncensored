package com.metrolist.shared.youtube.playback

import com.metrolist.shared.playback.PlaybackFailureCategory
import com.metrolist.shared.playback.PlaybackRecoveryAction
import com.metrolist.shared.playback.PlaybackRecoveryPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UncensoredFailureAttributionTest {
    @Test
    fun uncensoredAudioUsesExplicitSourceVideoId() {
        assertEquals(
            "mv_12345678",
            resolveFailureVideoId(
                videoId = "album_12345",
                sourceVideoId = "mv_12345678",
                lastExtractedVideoId = null,
                wantVideo = false,
            ),
        )
    }

    @Test
    fun audioModeFallsBackToLastExtractedUncensoredVideoId() {
        assertEquals(
            "mv_12345678",
            resolveFailureVideoId(
                videoId = "album_12345",
                sourceVideoId = null,
                lastExtractedVideoId = "mv_12345678",
                wantVideo = false,
            ),
        )
    }

    @Test
    fun videoModeDoesNotUseStaleUncensoredVideoId() {
        assertEquals(
            "album_12345",
            resolveFailureVideoId(
                videoId = "album_12345",
                sourceVideoId = null,
                lastExtractedVideoId = "mv_12345678",
                wantVideo = true,
            ),
        )
    }

    @Test
    fun recoveryPolicyPreservesUncensoredOnUrlExpiryAndNetworkButFallsBackOnClientRetry() {
        val uncensored =
            PlaybackResource(
                videoId = "album_12345",
                url = "https://audio.example/mv.m4a",
                headers = emptyMap(),
                loudnessDb = null,
                expiresAt = null,
                contentLengthBytes = 1024L,
                mimeType = "audio/mp4",
                clientName = "TEST",
                profileId = "TEST",
                musicVideoId = "mv_12345678",
                isUncensoredAudio = true,
            )

        assertFalse(
            PlaybackRecoveryPolicy.shouldFallbackFromUncensoredAudio(
                uncensored,
                PlaybackRecoveryAction.REFRESH_URL,
                PlaybackFailureCategory.URL_EXPIRED,
            ),
        )
        assertFalse(
            PlaybackRecoveryPolicy.shouldFallbackFromUncensoredAudio(
                uncensored,
                PlaybackRecoveryAction.INVALIDATE_NETWORK,
                PlaybackFailureCategory.NETWORK,
            ),
        )
        assertTrue(
            PlaybackRecoveryPolicy.shouldFallbackFromUncensoredAudio(
                uncensored,
                PlaybackRecoveryAction.RETRY_CLIENT,
                PlaybackFailureCategory.CDN_FORBIDDEN,
            ),
        )
    }
}
