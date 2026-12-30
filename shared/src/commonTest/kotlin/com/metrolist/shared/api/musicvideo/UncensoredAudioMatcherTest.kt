package com.metrolist.shared.api.musicvideo

import com.metrolist.shared.api.YouTubeWebVideoCandidate
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SearchResultPage
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.extractFirstUncensoredCandidate
import com.russhwolf.settings.MapSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UncensoredAudioMatcherTest {
    private fun song(
        id: String,
        title: String,
        artist: String,
        duration: Long,
        artistId: String? = null,
        isExplicit: Boolean = true,
    ) = SongItem(
        id = id,
        title = title,
        thumbnail = null,
        artists = listOf(ArtistTiny(artistId, artist)),
        album = null,
        duration = duration,
        isExplicit = isExplicit,
        musicVideoType = "MUSIC_VIDEO_TYPE_ATV",
    )

    @Test
    fun durationTakesPrecedenceOverOfficialChannelForShortTitles() {
        val track = song("24W0OiP-tzc", "Як 2", "Скриптонит", 164L, artistId = "UCscript")
        val ranked =
            UncensoredAudioMatcher.rankCandidates(
                track = track,
                trackDurationSeconds = 164L,
                candidates =
                    listOf(
                        YouTubeWebVideoCandidate(
                            videoId = "KrLPqYtwxE4",
                            title = "Скриптонит - Як 2",
                            ownerName = "Скриптонит",
                            ownerChannelId = "UCscript",
                            durationSeconds = 290L,
                            isOfficialArtistChannel = true,
                        ),
                        YouTubeWebVideoCandidate(
                            videoId = "Kzj06DFbS38",
                            title = "Скриптонит - Як 2",
                            ownerName = "Archive Channel",
                            durationSeconds = 164L,
                        ),
                        YouTubeWebVideoCandidate(
                            videoId = "wrongYak300",
                            title = "Скриптонит - Як 3",
                            ownerName = "Archive Channel",
                            durationSeconds = 164L,
                        ),
                        YouTubeWebVideoCandidate(
                            videoId = "wrongYak200",
                            title = "Скриптонит - Як 20",
                            ownerName = "Archive Channel",
                            durationSeconds = 164L,
                        ),
                        YouTubeWebVideoCandidate(
                            videoId = "wrongMedley",
                            title = "Скриптонит - Як 2 / Похвастаться",
                            ownerName = "Archive Channel",
                            durationSeconds = 164L,
                        ),
                    ),
            )

        assertEquals(listOf("Kzj06DFbS38"), ranked.map { it.candidate.videoId })
        assertEquals(UncensoredCandidateTier.GENERAL_UPLOAD, ranked.single().tier)
    }

    @Test
    fun rejectsShortTitlePrefixCollisionsAndFoldsYoToYe() {
        val chp = song("kCV97iRL92s", "ЧП", "Баста", 316L)
        val chpRanked =
            UncensoredAudioMatcher.rankCandidates(
                track = chp,
                trackDurationSeconds = 316L,
                candidates =
                    listOf(
                        YouTubeWebVideoCandidate("wrongChpu01", "Баста - ЧПУ", "Fan", durationSeconds = 316L),
                        YouTubeWebVideoCandidate("OC1nLTgyHhM", "Баста - ЧП", "Fan", durationSeconds = 316L),
                    ),
            )
        assertEquals(listOf("OC1nLTgyHhM"), chpRanked.map { it.candidate.videoId })

        val yoTrack = song("yoTrack0001", "Звёзды", "Ёлка", 200L)
        val yoRanked =
            UncensoredAudioMatcher.rankCandidates(
                track = yoTrack,
                trackDurationSeconds = 200L,
                candidates =
                    listOf(
                        YouTubeWebVideoCandidate("yeCandidate", "Елка - Звезды (без цензуры)", "Archive", durationSeconds = 200L),
                    ),
            )
        assertEquals(listOf("yeCandidate"), yoRanked.map { it.candidate.videoId })
        assertEquals(UncensoredCandidateTier.EXPLICIT_UNCENSORED_UPLOAD, yoRanked.single().tier)
    }

    @Test
    fun enforcesRejectionVocabularyPrecedenceAndAllowsOwnTrackWords() {
        val track = song("track000001", "Монетка", "ЛСП", 201L)
        val candidates =
            listOf(
                YouTubeWebVideoCandidate("rejBezMata1", "ЛСП - Монетка (без мата)", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejKaraoke1", "ЛСП - Монетка караоке", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejMinus001", "ЛСП - Монетка минус", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejSlowed01", "ЛСП - Монетка slowed reverb", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejClean001", "ЛСП - Монетка (Clean Edit)", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejNonExpl1", "ЛСП - Монетка (non explicit)", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejNotUnce1", "ЛСП - Монетка (not uncensored)", "Chan", durationSeconds = 201L),
                YouTubeWebVideoCandidate("rejTopic001", "ЛСП - Монетка", "ЛСП - Topic", durationSeconds = 201L, isTopicChannel = true),
                YouTubeWebVideoCandidate("rejLive0001", "ЛСП - Монетка", "ЛСП", durationSeconds = 201L, isLive = true),
                YouTubeWebVideoCandidate("rejShort001", "ЛСП - Монетка", "ЛСП", durationSeconds = 201L, isShort = true),
                YouTubeWebVideoCandidate("okUnCensor1", "ЛСП - Монетка (un censored)", "Archive", durationSeconds = 201L),
                YouTubeWebVideoCandidate(
                    "okOac000001",
                    "ЛСП - Монетка (Official Audio)",
                    "ЛСП",
                    durationSeconds = 201L,
                    isOfficialArtistChannel = true,
                ),
            )

        val ranked = UncensoredAudioMatcher.rankCandidates(track, 201L, candidates)
        assertEquals(listOf("okOac000001", "okUnCensor1"), ranked.map { it.candidate.videoId })
        assertEquals(UncensoredCandidateTier.OFFICIAL_ARTIST_CHANNEL, ranked[0].tier)
        assertEquals(UncensoredCandidateTier.EXPLICIT_UNCENSORED_UPLOAD, ranked[1].tier)

        val minusTrack = song("minusTrack1", "Минус", "Артист", 180L)
        val minusRanked =
            UncensoredAudioMatcher.rankCandidates(
                track = minusTrack,
                trackDurationSeconds = 180L,
                candidates =
                    listOf(
                        YouTubeWebVideoCandidate("okMinus0001", "Артист - Минус", "Archive", durationSeconds = 180L),
                        YouTubeWebVideoCandidate("rejMinusKar", "Артист - Минус (караоке)", "Archive", durationSeconds = 180L),
                    ),
            )
        assertEquals(listOf("okMinus0001"), minusRanked.map { it.candidate.videoId })
    }

    @Test
    fun resolverRejectsArtTrackWebCandidatesAndKeepsMusicVideoCacheSeparate() =
        runBlocking {
            val settings = Settings(MapSettings())
            val track = song("vech_track", "Вечеринка", "Скриптонит", 364L, artistId = "UCscript")
            val atvMirror = track.copy(id = "k8AlziJpQBw", musicVideoType = "MUSIC_VIDEO_TYPE_ATV")
            val ugcUpload = track.copy(id = "ugcUpload01", musicVideoType = "MUSIC_VIDEO_TYPE_UGC")

            val resolver =
                MusicVideoResolver(
                    search = { _, _ -> SearchResultPage(emptyList()) },
                    counterpartLookup = { null },
                    albumLookup = { null },
                    songLookup = { id ->
                        when (id) {
                            atvMirror.id -> atvMirror
                            ugcUpload.id -> ugcUpload
                            else -> null
                        }
                    },
                    onClearCounterpartCache = {},
                    onEvictCounterpartCache = {},
                    webVideoSearch = {
                        listOf(
                            YouTubeWebVideoCandidate(
                                videoId = atvMirror.id,
                                title = "Скриптонит - Вечеринка",
                                ownerName = "Скриптонит",
                                ownerChannelId = "UCscript",
                                durationSeconds = 364L,
                                isOfficialArtistChannel = true,
                            ),
                            YouTubeWebVideoCandidate(
                                videoId = ugcUpload.id,
                                title = "Скриптонит - Вечеринка (без цензуры)",
                                ownerName = "Archive",
                                durationSeconds = 364L,
                            ),
                        )
                    },
                    settings = settings,
                )

            val versions = resolver.findUncensoredVersions(track)
            assertEquals(listOf("ugcUpload01"), versions.map { it.id })
            assertTrue(settings.uncensoredAudioCacheJson.contains("ugcUpload01"))
            assertFalse(settings.musicVideoCacheJson.contains("ugcUpload01"))

            val cachedResolver =
                MusicVideoResolver(
                    search = { _, _ -> error("should not search on uncensored cache hit") },
                    counterpartLookup = { error("should not lookup counterpart on uncensored cache hit") },
                    albumLookup = { error("should not lookup album on uncensored cache hit") },
                    songLookup = { error("should not lookup song on uncensored cache hit") },
                    onClearCounterpartCache = {},
                    onEvictCounterpartCache = {},
                    webVideoSearch = { error("should not run web search on uncensored cache hit") },
                    settings = settings,
                )
            assertEquals(listOf("ugcUpload01"), cachedResolver.findUncensoredVersions(track).map { it.id })
        }

    @Test
    fun transientSearchFailureIsNotNegativeCached() =
        runBlocking {
            val settings = Settings(MapSettings())
            val track = song("trans_track", "Холод", "OG Buda", 203L)
            val ugcUpload = track.copy(id = "YCPrqPHhxNA", musicVideoType = "MUSIC_VIDEO_TYPE_UGC")
            var webCalls = 0

            val resolver =
                MusicVideoResolver(
                    search = { _, _ -> SearchResultPage(emptyList()) },
                    counterpartLookup = { null },
                    albumLookup = { null },
                    songLookup = { id -> if (id == ugcUpload.id) ugcUpload else null },
                    onClearCounterpartCache = {},
                    onEvictCounterpartCache = {},
                    webVideoSearch = {
                        webCalls++
                        if (webCalls <= 2) {
                            throw IllegalStateException("temporary network error")
                        }
                        listOf(
                            YouTubeWebVideoCandidate(
                                videoId = ugcUpload.id,
                                title = "OG Buda - Холод (без цензуры)",
                                ownerName = "Archive",
                                durationSeconds = 203L,
                            ),
                        )
                    },
                    settings = settings,
                )

            assertEquals(emptyList(), resolver.findUncensoredVersions(track))
            assertFalse(settings.uncensoredAudioCacheJson.contains(track.id))

            val recovered = resolver.findUncensoredVersions(track)
            assertEquals(listOf("YCPrqPHhxNA"), recovered.map { it.id })
            assertTrue(settings.uncensoredAudioCacheJson.contains("YCPrqPHhxNA"))
        }

    @Test
    fun confirmedEmptySearchIsNegativeCached() =
        runBlocking {
            val settings = Settings(MapSettings())
            val track = song("empty_track", "Пабло", "163ONMYNECK", 234L)
            var webCalls = 0

            val resolver =
                MusicVideoResolver(
                    search = { _, _ -> SearchResultPage(emptyList()) },
                    counterpartLookup = { null },
                    albumLookup = { null },
                    songLookup = { null },
                    onClearCounterpartCache = {},
                    onEvictCounterpartCache = {},
                    webVideoSearch = {
                        webCalls++
                        emptyList()
                    },
                    settings = settings,
                )

            assertEquals(emptyList(), resolver.findUncensoredVersions(track))
            assertTrue(settings.uncensoredAudioCacheJson.contains(track.id))
            val callsAfterFirst = webCalls

            assertEquals(emptyList(), resolver.findUncensoredVersions(track))
            assertEquals(callsAfterFirst, webCalls)
        }

    @Test
    fun slowSecondaryWebSearchPreservesAlreadyFoundOfficialMatch() =
        runBlocking {
            val settings = Settings(MapSettings())
            val track = song("k9VITdaYSOY", "Монетка", "ЛСП", 201L)
            val officialMv = track.copy(id = "unrs1wnz0r4", musicVideoType = "MUSIC_VIDEO_TYPE_OMV")

            val resolver =
                MusicVideoResolver(
                    search = { _, _ -> SearchResultPage(emptyList()) },
                    counterpartLookup = {
                        MusicVideoCounterpart(
                            sourceVideoId = track.id,
                            targetVideoId = officialMv.id,
                            targetMusicVideoType = officialMv.musicVideoType,
                            positionMap = null,
                            targetSong = officialMv,
                        )
                    },
                    albumLookup = { null },
                    songLookup = { id -> if (id == officialMv.id) officialMv else null },
                    onClearCounterpartCache = {},
                    onEvictCounterpartCache = {},
                    webVideoSearch = {
                        delay(5_000L)
                        emptyList()
                    },
                    settings = settings,
                )

            val versions = resolver.findUncensoredVersions(track, timeoutMs = 250L)
            assertEquals(listOf("unrs1wnz0r4"), versions.map { it.id })
        }

    @Test
    fun rankedCandidateFallbackTriesNextCandidateWhenFirstFails() =
        runBlocking {
            val first = song("cand_first1", "Монетка", "ЛСП", 201L)
            val second = song("cand_secon2", "Монетка", "ЛСП", 201L)
            val failedIds = mutableListOf<String>()

            val chosen =
                extractFirstUncensoredCandidate(
                    candidates = listOf(first, second),
                    deadlineMs = 10_000L,
                    nowMs = { 1_000L },
                    extract = { candidate ->
                        if (candidate.id == first.id) {
                            throw IllegalStateException("first candidate unavailable")
                        }
                        "stream:${candidate.id}"
                    },
                    onCandidateFailure = { candidate, _ -> failedIds += candidate.id },
                )

            assertEquals(listOf("cand_first1"), failedIds)
            assertEquals("stream:cand_secon2", chosen)
        }
}
