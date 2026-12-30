package com.metrolist.shared.settings

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.youtube.playback.resolveAudioSourceCandidates
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioSourceOverridesTest {
    @Test
    fun deserializesValidPinsAndAlbumOverrides() {
        val parsed = AudioSourceOverrides.deserialize("""{"24W0OiP-tzc":"Kzj06DFbS38","k9VITdaYSOY":""}""")
        assertEquals("Kzj06DFbS38", parsed["24W0OiP-tzc"])
        assertEquals(AudioSourceOverrides.ALBUM, parsed["k9VITdaYSOY"])
    }

    @Test
    fun rejectsSelfPinsInvalidVideoIdsAndOversizedMaps() {
        assertFailsWith<IllegalArgumentException> {
            AudioSourceOverrides.deserialize("""{"24W0OiP-tzc":"24W0OiP-tzc"}""")
        }
        assertFailsWith<IllegalArgumentException> {
            AudioSourceOverrides.deserialize("""{"24W0OiP-tzc":"too-short"}""")
        }
        assertFailsWith<IllegalArgumentException> {
            AudioSourceOverrides.deserialize("""{"":"Kzj06DFbS38"}""")
        }
        assertFalse(AudioSourceOverrides.isVideoId("bad id"))
        assertTrue(AudioSourceOverrides.isVideoId("Kzj06DFbS38"))
    }

    @Test
    fun setClearAndDiffWorkAgainstSharedSettings() {
        val previous = Settings.sharedOverrideForTest()
        Settings.replaceSharedForTest(Settings(MapSettings()))
        try {
            AudioSourceOverrides.set("24W0OiP-tzc", "Kzj06DFbS38")
            assertEquals("Kzj06DFbS38", AudioSourceOverrides.get("24W0OiP-tzc"))
            assertEquals(
                setOf("24W0OiP-tzc"),
                AudioSourceOverrides.changedSongIds(emptyMap(), Settings.shared.audioSourceOverrides),
            )
            AudioSourceOverrides.set("24W0OiP-tzc", AudioSourceOverrides.ALBUM)
            assertEquals(AudioSourceOverrides.ALBUM, AudioSourceOverrides.get("24W0OiP-tzc"))
            AudioSourceOverrides.clear("24W0OiP-tzc")
            assertEquals(null, AudioSourceOverrides.get("24W0OiP-tzc"))
        } finally {
            Settings.replaceSharedForTest(previous)
        }
    }

    @Test
    fun deserializeOrEmptyToleratesCorruptOrInvalidJson() {
        assertEquals(emptyMap(), AudioSourceOverrides.deserializeOrEmpty("not-json"))
        assertEquals(emptyMap(), AudioSourceOverrides.deserializeOrEmpty("""{"24W0OiP-tzc":"24W0OiP-tzc"}"""))
        assertEquals(emptyMap(), AudioSourceOverrides.deserializeOrEmpty("""{"24W0OiP-tzc":"bad"}"""))
        assertEquals(
            mapOf("24W0OiP-tzc" to "Kzj06DFbS38"),
            AudioSourceOverrides.deserializeOrEmpty("""{"24W0OiP-tzc":"Kzj06DFbS38"}"""),
        )
    }

    @Test
    fun resolveAudioSourceCandidatesHonorsAlbumPinAndAutomaticModes() =
        runBlocking {
            val song =
                SongItem(
                    id = "24W0OiP-tzc",
                    title = "Як 2",
                    thumbnail = null,
                    artists = emptyList(),
                    album = null,
                    duration = 164L,
                )
            val autoMatch = song.copy(id = "autoMatch01")
            var autoCalls = 0

            val albumResult =
                resolveAudioSourceCandidates(
                    videoId = song.id,
                    sourceSong = song,
                    allowUncensoredVersion = true,
                    pinnedSource = AudioSourceOverrides.ALBUM,
                    automaticLookup = {
                        autoCalls++
                        listOf(autoMatch)
                    },
                )
            assertEquals(emptyList(), albumResult)
            assertEquals(0, autoCalls)

            val pinnedResult =
                resolveAudioSourceCandidates(
                    videoId = song.id,
                    sourceSong = song,
                    allowUncensoredVersion = false,
                    pinnedSource = "Kzj06DFbS38",
                    automaticLookup = {
                        autoCalls++
                        listOf(autoMatch)
                    },
                )
            assertEquals(listOf("Kzj06DFbS38"), pinnedResult.map { it.id })
            assertEquals(0, autoCalls)

            val autoResult =
                resolveAudioSourceCandidates(
                    videoId = song.id,
                    sourceSong = song,
                    allowUncensoredVersion = true,
                    pinnedSource = null,
                    automaticLookup = {
                        autoCalls++
                        listOf(autoMatch)
                    },
                )
            assertEquals(listOf("autoMatch01"), autoResult.map { it.id })
            assertEquals(1, autoCalls)
        }
}
