package com.metrolist.shared.api.musicvideo

import com.metrolist.shared.api.YouTubeWebVideoCandidate
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.model.AlbumPage
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.MusicVideoType
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SearchResultPage
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.model.canSwitchToAudioTrack
import com.metrolist.shared.model.canSwitchToMusicVideo
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isLiveType
import com.metrolist.shared.model.isOfficialVideoType
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.model.isVideoType
import com.metrolist.shared.model.parseMusicVideoType
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.youtube.logging.YtLogger
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.koin.mp.KoinPlatform
import kotlin.math.abs
import kotlin.time.Clock

private const val NON_RUSSIAN_CYRILLIC_CHARS = "іїєґўјљњђћџѕѓќІЇЄҐЎЈЉЊЂЋЏЅЃЌ"

internal fun String.hasAnyCyrillic(): Boolean = any { it in '\u0400'..'\u04FF' }

internal fun String.hasNonRussianCyrillic(): Boolean = any { it in NON_RUSSIAN_CYRILLIC_CHARS }

internal fun String.hasRussianCyrillic(): Boolean = !hasNonRussianCyrillic() && any { it in '\u0410'..'\u044F' || it == 'Ё' || it == 'ё' }

private fun isOfficialOrLiveVideoType(type: String?): Boolean =
    isOfficialVideoType(type) || type?.contains("LIVE", ignoreCase = true) == true

private fun acceptsMusicVideoType(type: String?): Boolean = type == null || isOfficialOrLiveVideoType(type)

private fun acceptsMusicTrackType(type: String?): Boolean =
    type == null || parseMusicVideoType(type) == MusicVideoType.ATV || !isVideoType(type)

sealed interface MusicVideoResult {
    data class Found(
        val videoId: String,
        val positionMap: CounterpartPositionMap? = null,
        val source: CounterpartResolutionSource = CounterpartResolutionSource.HEURISTIC,
        val targetSong: SongItem? = null,
    ) : MusicVideoResult

    data object NotFound : MusicVideoResult

    data object Error : MusicVideoResult
}

sealed interface MusicTrackResult {
    data class Found(
        val song: SongItem,
        val positionMap: CounterpartPositionMap? = null,
        val source: CounterpartResolutionSource = CounterpartResolutionSource.HEURISTIC,
    ) : MusicTrackResult

    data object NotFound : MusicTrackResult

    data object Error : MusicTrackResult
}

class MusicVideoResolver(
    private val search: suspend (query: String, filter: SearchFilter) -> SearchResultPage = { query, filter ->
        GlobalYouTubeRepository.instance.searchFiltered(query, filter, recordSearchHistory = false, allowOfflineFallback = false)
    },
    private val counterpartLookup: suspend (SongItem) -> MusicVideoCounterpart? = { item ->
        GlobalYouTubeRepository.instance.getMusicVideoCounterpart(item.id, item.endpointParams)
    },
    private val albumLookup: suspend (String) -> AlbumPage? = { albumId ->
        GlobalYouTubeRepository.instance.getAlbumVideoPage(albumId)
            ?: GlobalYouTubeRepository.instance.getAlbum(albumId)
    },
    private val songLookup: suspend (String) -> SongItem? = { videoId ->
        GlobalYouTubeRepository.instance.getSongMetadata(videoId)
    },
    private val onClearCounterpartCache: () -> Unit = {
        GlobalYouTubeRepository.instance.clearCounterpartCache()
    },
    private val onEvictCounterpartCache: (String) -> Unit = { videoId ->
        GlobalYouTubeRepository.instance.evictCounterpartCache(videoId)
    },
    private val webVideoSearch: suspend (String) -> List<YouTubeWebVideoCandidate> = { query ->
        GlobalYouTubeRepository.instance.searchYouTubeWebVideos(query)
    },
    private val cachedLyricsLookup: suspend (String) -> String? = { videoId ->
        KoinPlatform
            .getKoinOrNull()
            ?.getOrNull<MusicDatabase>()
            ?.dao()
            ?.cachedLyrics(videoId)
            ?.lyrics
    },
    private val settings: Settings = Settings.shared,
    private val clock: Clock = Clock.System,
) {
    private data class CacheEntry(
        val videoId: String?,
        val cachedAtMs: Long,
        val positionMap: CounterpartPositionMap? = null,
    )

    private data class UncensoredCacheEntry(
        val candidateIds: List<String>,
        val cachedAtMs: Long,
    )

    private val cache = mutableMapOf<String, CacheEntry>()
    private val uncensoredCache = mutableMapOf<String, UncensoredCacheEntry>()
    private val authoritativeCache = mutableMapOf<String, Pair<Long, MusicVideoCounterpart>>()
    private val localizedSongs = LinkedHashMap<Pair<Long, String>, SongItem>()
    private val resolvedSongs = LinkedHashMap<String, SongItem>()
    private val trackMetadata = LinkedHashMap<String, SongItem>()

    private data class TrackLookupKey(
        val videoId: String,
        val musicVideoType: String?,
        val title: String,
        val artists: List<ArtistTiny>,
        val canonicalTitle: String?,
        val canonicalArtists: List<ArtistTiny>?,
        val duration: Long?,
        val endpointParams: String?,
        val session: List<String>,
        val contentFilterVersion: Int,
    )

    private val trackCache = mutableMapOf<TrackLookupKey, Pair<Long, MusicTrackResult>>()
    private val trackInFlight = mutableMapOf<TrackLookupKey, CompletableDeferred<MusicTrackResult>>()
    private var cacheGeneration = 0L
    private val inFlight = mutableMapOf<String, CompletableDeferred<MusicVideoResult>>()
    private val cacheMutex = Mutex()
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    init {
        loadCacheFromDisk()
        loadUncensoredCacheFromDisk()
    }

    private val cyrillicLyrics = linkedMapOf<String, Boolean>()

    private suspend fun readCachedLyrics(videoId: String): String? =
        try {
            cachedLyricsLookup(videoId)?.takeIf(String::isNotBlank)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private suspend fun hasCyrillicText(song: SongItem): Boolean {
        if (song.hasCyrillicMetadata() || russianMetadata(song.id)?.hasCyrillicMetadata() == true) return true
        if (readCachedLyrics(song.id)?.hasAnyCyrillic() == true) return true
        // Russian recordings can have only Latin letters in their title and credits.
        val generation = cacheMutex.withLock { cyrillicLyrics[song.id]?.let { return it } ?: cacheGeneration }
        val result =
            try {
                withTimeoutOrNull(LOCALIZED_METADATA_TIMEOUT_MS) { GlobalYouTubeRepository.instance.hasCyrillicLyrics(song.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return false
        cacheMutex.withLock {
            if (generation == cacheGeneration) {
                cyrillicLyrics[song.id] = result
                if (cyrillicLyrics.size > CACHE_MAX_ENTRIES) cyrillicLyrics.remove(cyrillicLyrics.keys.first())
            }
        }
        return result
    }

    private data class SourceOutcome<T>(
        val value: T,
        val failed: Boolean,
    )

    private data class UncensoredLookupOutcome(
        val candidates: List<SongItem>,
        val hadTransientFailure: Boolean,
    )

    suspend fun uncensoredCandidates(song: SongItem): List<SongItem> =
        coroutineScope {
            val ytMusicDeferred =
                async {
                    try {
                        search(buildVideoSearchQuery(song, includeOfficial = false), SearchFilter.VIDEO)
                            .items
                            .filterIsInstance<SongItem>()
                            .filter { it.id != song.id }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            val webDeferred =
                async {
                    try {
                        withTimeoutOrNull(WEB_SEARCH_TIMEOUT_MS) {
                            webVideoSearch(buildWebSearchQuery(song, uncensoredHint = false))
                        }.orEmpty()
                            .filter { it.videoId != song.id && !it.isTopicChannel && !it.isLive && !it.isShort }
                            .map { candidate ->
                                SongItem(
                                    id = candidate.videoId,
                                    title = candidate.title,
                                    thumbnail = null,
                                    artists = listOf(ArtistTiny(candidate.ownerChannelId, candidate.ownerName)),
                                    album = null,
                                    duration = candidate.durationSeconds,
                                    musicVideoType =
                                        if (candidate.isOfficialArtistChannel) {
                                            "MUSIC_VIDEO_TYPE_OMV"
                                        } else {
                                            "MUSIC_VIDEO_TYPE_UGC"
                                        },
                                )
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            (ytMusicDeferred.await() + webDeferred.await())
                .distinctBy { it.id }
                .take(15)
        }

    suspend fun findUncensoredVersion(song: SongItem): SongItem? = findUncensoredVersions(song).firstOrNull()

    suspend fun findUncensoredVersions(
        song: SongItem,
        timeoutMs: Long = UNCENSORED_LOOKUP_DEFAULT_TIMEOUT_MS,
    ): List<SongItem> {
        if (!isRussianExplicitSong(song)) {
            uncensoredDecision(song, null, "kept album track: no explicit or Cyrillic match")
            return emptyList()
        }
        val duration =
            song.duration?.takeIf { it > 0L } ?: trackMetadata(song.id)?.duration?.takeIf { it > 0L }
                ?: run {
                    uncensoredDecision(song, null, "kept album track: unknown track length")
                    return emptyList()
                }
        val track = song.copy(duration = duration)
        val cached = cachedUncensoredCandidates(track, duration)
        if (cached != null) {
            val primary = cached.firstOrNull()
            val message =
                if (primary == null) {
                    "kept album track: cached no uncensored match within 3 s of ${duration}s"
                } else {
                    "playing cached uncensored source ${primary.id} (${cached.size} candidate(s), track ${duration}s)"
                }
            uncensoredDecision(song, primary, message)
            return cached
        }

        val generation = cacheMutex.withLock { cacheGeneration }
        val outcome = resolveUncensoredCandidates(track, duration, timeoutMs)
        val candidates = outcome.candidates
        if (candidates.isNotEmpty() || !outcome.hadTransientFailure) {
            cacheUncensoredCandidates(track.id, candidates, generation)
        }
        val primary = candidates.firstOrNull()
        val message =
            when {
                primary != null -> {
                    "playing uncensored source ${primary.id} (${candidates.size} candidate(s), track ${duration}s, source ${primary.duration}s)"
                }

                outcome.hadTransientFailure -> {
                    "kept album track: uncensored lookup failed or timed out (not cached)"
                }

                else -> {
                    "kept album track: no matching official video or YouTube upload within 3 s of ${duration}s"
                }
            }
        uncensoredDecision(song, primary, message)
        return candidates
    }

    private suspend fun resolveUncensoredCandidates(
        track: SongItem,
        duration: Long,
        timeoutMs: Long,
    ): UncensoredLookupOutcome {
        val partialMutex = Mutex()
        var partialOfficial: SongItem? = null
        val partialVerified = mutableMapOf<Int, SongItem>()

        suspend fun snapshotPartial(): List<SongItem> =
            partialMutex.withLock {
                val combined = mutableListOf<SongItem>()
                val seenIds = mutableSetOf(track.id)
                partialOfficial?.let { official ->
                    if (seenIds.add(official.id)) combined += official
                }
                for (index in partialVerified.keys.sorted()) {
                    if (combined.size >= MAX_UNCENSORED_CANDIDATES) break
                    val candidate = partialVerified[index] ?: continue
                    if (seenIds.add(candidate.id)) combined += candidate
                }
                combined
            }

        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(1L)
        val webSearchTimeoutMs = minOf(WEB_SEARCH_TIMEOUT_MS, effectiveTimeoutMs)
        val verificationTimeoutMs = minOf(WEB_VERIFICATION_TIMEOUT_MS, effectiveTimeoutMs)

        val completed =
            withTimeoutOrNull(effectiveTimeoutMs) {
                coroutineScope {
                    val officialDeferred =
                        async {
                            try {
                                val official = matchingOfficialAudio(track, duration)
                                if (official != null) {
                                    partialMutex.withLock { partialOfficial = official }
                                }
                                SourceOutcome(official, failed = false)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                SourceOutcome<SongItem?>(null, failed = true)
                            }
                        }
                    val webBaseQuery = buildWebSearchQuery(track, uncensoredHint = false)
                    val webUncensoredQuery = buildWebSearchQuery(track, uncensoredHint = true)
                    val webBaseDeferred =
                        async {
                            try {
                                val results = withTimeoutOrNull(webSearchTimeoutMs) { webVideoSearch(webBaseQuery) }
                                if (results == null) {
                                    SourceOutcome(emptyList(), failed = true)
                                } else {
                                    SourceOutcome(results, failed = false)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                SourceOutcome(emptyList(), failed = true)
                            }
                        }
                    val webUncensoredDeferred =
                        async {
                            try {
                                val results = withTimeoutOrNull(webSearchTimeoutMs) { webVideoSearch(webUncensoredQuery) }
                                if (results == null) {
                                    SourceOutcome(emptyList(), failed = true)
                                } else {
                                    SourceOutcome(results, failed = false)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                SourceOutcome(emptyList(), failed = true)
                            }
                        }

                    val officialOutcome = officialDeferred.await()
                    val webBaseOutcome = webBaseDeferred.await()
                    val webUncensoredOutcome = webUncensoredDeferred.await()

                    val official = officialOutcome.value
                    val rawWebCandidates = (webBaseOutcome.value + webUncensoredOutcome.value).distinctBy { it.videoId }
                    val rankedWeb =
                        UncensoredAudioMatcher.rankCandidates(
                            track = track,
                            trackDurationSeconds = duration,
                            candidates = rawWebCandidates,
                            allowGeneralUploads = track.isMarkedExplicit(),
                        )

                    val shortlist =
                        rankedWeb
                            .filter { it.candidate.videoId != track.id && it.candidate.videoId != official?.id }
                            .take(MAX_WEB_VERIFICATIONS)
                    val verificationCompleted =
                        if (shortlist.isEmpty()) {
                            true
                        } else {
                            withTimeoutOrNull(verificationTimeoutMs) {
                                coroutineScope {
                                    shortlist
                                        .mapIndexed { index, ranked ->
                                            async {
                                                val verifiedSong = verifyWebCandidate(ranked.candidate, duration)
                                                if (verifiedSong != null) {
                                                    partialMutex.withLock { partialVerified[index] = verifiedSong }
                                                }
                                            }
                                        }.awaitAll()
                                }
                                true
                            } == true
                        }

                    UncensoredLookupOutcome(
                        candidates = snapshotPartial(),
                        hadTransientFailure =
                            officialOutcome.failed ||
                                webBaseOutcome.failed ||
                                webUncensoredOutcome.failed ||
                                !verificationCompleted,
                    )
                }
            }

        return completed ?: UncensoredLookupOutcome(candidates = snapshotPartial(), hadTransientFailure = true)
    }

    private suspend fun verifyWebCandidate(
        candidate: YouTubeWebVideoCandidate,
        trackDuration: Long,
    ): SongItem? {
        val metadata =
            try {
                withTimeoutOrNull(LOCALIZED_METADATA_TIMEOUT_MS) { songLookup(candidate.videoId) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        if (metadata != null) {
            // Auto-generated Art Tracks carry the same censored album recording.
            if (parseMusicVideoType(metadata.musicVideoType) == MusicVideoType.ATV) return null
            if (metadata.isLive || isLiveType(metadata.musicVideoType)) return null
            val verifiedDuration = metadata.duration?.takeIf { it > 0L } ?: candidate.durationSeconds
            val normalized = metadata.copy(duration = verifiedDuration)
            return normalized.takeIf { it.durationMatches(trackDuration) }
        }
        // Unverified Official Artist Channel rows can be Art Tracks when queue lookup is unavailable.
        if (candidate.isOfficialArtistChannel) return null
        val duration = candidate.durationSeconds?.takeIf { it > 0L } ?: return null
        if (abs(duration - trackDuration) > UNCENSORED_VERSION_MAX_DURATION_DIFF_SECONDS) return null
        return SongItem(
            id = candidate.videoId,
            title = candidate.title,
            thumbnail = null,
            artists = listOf(ArtistTiny(candidate.ownerChannelId, candidate.ownerName)),
            album = null,
            duration = duration,
            musicVideoType = "MUSIC_VIDEO_TYPE_UGC",
        )
    }

    private fun buildWebSearchQuery(
        song: SongItem,
        uncensoredHint: Boolean,
    ): String {
        val artistPart =
            song.artists
                .map { it.name.trim() }
                .filter { it.isNotBlank() }
                .take(2)
                .joinToString(" ")
        val base = listOf(artistPart, song.title.trim()).filter { it.isNotBlank() }.joinToString(" ")
        return if (uncensoredHint) "$base без цензуры" else base
    }

    private suspend fun matchingOfficialAudio(
        track: SongItem,
        duration: Long,
    ): SongItem? {
        suspend fun officialAudio(found: MusicVideoResult.Found): SongItem? {
            // Album video pages sometimes report the track length instead of the video's own length.
            val video = songLookup(found.videoId) ?: return null
            val type = video.musicVideoType ?: found.targetSong?.musicVideoType
            return video.takeIf {
                it.id != track.id && isOfficialVideoType(type) &&
                    it.durationMatches(duration) && MusicVideoMatcher.hasSameAudioVariant(it, track)
            }
        }

        val direct = resolveMusicVideo(track) as? MusicVideoResult.Found
        if (direct != null) {
            officialAudio(direct)?.let { return it }
            // The video toggle can select a live performance or a longer edit.
            val videos = search(buildVideoSearchQuery(track, includeOfficial = false), SearchFilter.VIDEO)
            val eligible =
                videos.items.filterIsInstance<SongItem>().filter {
                    it.id != direct.videoId && isOfficialVideoType(it.musicVideoType) &&
                        it.durationMatches(duration) && MusicVideoMatcher.hasSameAudioVariant(it, track)
                }
            MusicVideoMatcher.findBestMatch(track, eligible)?.let { match ->
                officialAudio(MusicVideoResult.Found(match.id, targetSong = match))?.let { return it }
            }
        }

        // A reissue can lack the original release's video link. Keep the queue item unchanged.
        val songs = search(buildVideoSearchQuery(track, includeOfficial = false), SearchFilter.SONG)
        val title = MusicVideoMatcher.normalizeTitle(track.title)
        val duplicates =
            songs.items
                .filterIsInstance<SongItem>()
                .filter { it.canSwitchToMusicVideo && MusicVideoMatcher.normalizeTitle(it.title) == title }
                .distinctBy { it.id }
                .toMutableList()
        repeat(MAX_DUPLICATE_LOOKUPS) {
            val duplicate = MusicVideoMatcher.findBestTrackMatch(track, duplicates) ?: return null
            duplicates.remove(duplicate)
            val sibling = duplicate.takeIf { (it.duration ?: 0L) > 0L } ?: songLookup(duplicate.id) ?: return@repeat
            if (!sibling.durationMatches(duration)) return@repeat
            val linked = resolveMusicVideo(sibling) as? MusicVideoResult.Found ?: return@repeat
            officialAudio(linked)?.let { return it }
        }
        return null
    }

    private fun SongItem.durationMatches(seconds: Long): Boolean =
        duration?.let { it > 0L && abs(it - seconds) <= UNCENSORED_VERSION_MAX_DURATION_DIFF_SECONDS } == true

    private fun uncensoredDecision(
        song: SongItem,
        video: SongItem?,
        message: String,
    ): SongItem? {
        PlaybackEventLog.info(PlaybackEventKind.RESOLVE, "Uncensored Russian songs: $message", videoId = song.id)
        return video
    }

    suspend fun isRussianExplicitSong(
        song: SongItem,
        includeUnbadged: Boolean = settings.uncensoredRussianIncludeUnbadged,
    ): Boolean {
        if (!song.canSwitchToMusicVideo) return false
        if (includeUnbadged && !song.isMarkedExplicit()) {
            if (song.hasNonRussianCyrillicMetadata()) return false
            if (song.hasRussianCyrillicMetadata()) return true
            val localLyrics = readCachedLyrics(song.id)
            if (localLyrics != null) {
                if (localLyrics.hasNonRussianCyrillic()) return false
                if (localLyrics.hasRussianCyrillic()) return true
            }
            return false
        }
        if (!song.isMarkedExplicit() && !song.hasCyrillicMetadata()) return false
        if (!song.isMarkedExplicit() && trackMetadata(song.id)?.isMarkedExplicit() != true) return false
        return hasCyrillicText(song)
    }

    private fun SongItem.isMarkedExplicit(): Boolean = isExplicit || explicitness == true

    private suspend fun trackMetadata(videoId: String): SongItem? {
        cacheMutex.withLock { trackMetadata[videoId]?.let { return it } }
        val metadata =
            try {
                withTimeoutOrNull(LOCALIZED_METADATA_TIMEOUT_MS) { songLookup(videoId) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return null
        cacheMutex.withLock {
            trackMetadata[videoId] = metadata
            if (trackMetadata.size > CACHE_MAX_ENTRIES) trackMetadata.remove(trackMetadata.keys.first())
        }
        return metadata
    }

    private suspend fun russianMetadata(videoId: String): SongItem? {
        val repository = GlobalYouTubeRepository.instance
        val key = repository.sessionSnapshot().generation to videoId
        val generation =
            cacheMutex.withLock {
                localizedSongs[key]?.let { return it }
                cacheGeneration
            }
        val metadata =
            try {
                withTimeoutOrNull(LOCALIZED_METADATA_TIMEOUT_MS) {
                    repository.getLocalizedSongMetadata(videoId, "ru")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return null
        cacheMutex.withLock {
            if (generation == cacheGeneration) {
                localizedSongs[key] = metadata
                if (localizedSongs.size > CACHE_MAX_ENTRIES) localizedSongs.remove(localizedSongs.keys.first())
            }
        }
        return metadata
    }

    private fun SongItem.metadataTexts(): List<String> =
        buildList {
            add(title)
            canonicalTitle?.let(::add)
            artists.forEach { add(it.name) }
            canonicalArtists.orEmpty().forEach { add(it.name) }
        }

    private fun SongItem.hasCyrillicMetadata(): Boolean = metadataTexts().any { it.hasAnyCyrillic() }

    private fun SongItem.hasNonRussianCyrillicMetadata(): Boolean = metadataTexts().any { it.hasNonRussianCyrillic() }

    private fun SongItem.hasRussianCyrillicMetadata(): Boolean =
        !hasNonRussianCyrillicMetadata() && metadataTexts().any { it.hasRussianCyrillic() }

    suspend fun resolveMusicVideo(song: SongItem): MusicVideoResult {
        if (!song.canSwitchToMusicVideo) return MusicVideoResult.NotFound
        while (true) {
            val request = CompletableDeferred<MusicVideoResult>()
            val (inFlightRequest, generation) =
                cacheMutex.withLock {
                    inFlight.getOrPut(song.id) { request } to cacheGeneration
                }
            if (inFlightRequest !== request) {
                try {
                    return inFlightRequest.await()
                } catch (error: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    cacheMutex.withLock { if (inFlight[song.id] === inFlightRequest) inFlight.remove(song.id) }
                    continue
                }
            }
            return try {
                val result = resolveMusicVideoUncoalesced(song, generation)
                cacheMutex.withLock {
                    val current = if (generation == cacheGeneration) result else MusicVideoResult.Error
                    request.complete(current)
                    current
                }
            } catch (e: CancellationException) {
                request.completeExceptionally(e)
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "media link lookup failed type=${e::class.simpleName ?: "unknown"}")
                request.complete(MusicVideoResult.Error)
                MusicVideoResult.Error
            } finally {
                withContext(NonCancellable) {
                    cacheMutex.withLock { if (inFlight[song.id] === request) inFlight.remove(song.id) }
                }
            }
        }
    }

    private suspend fun resolveMusicVideoUncoalesced(
        song: SongItem,
        generation: Long,
    ): MusicVideoResult {
        YtLogger.d(TAG, "resolveMusicVideo start")
        val cachedResult = cachedMusicVideoResult(song)
        if (cachedResult is MusicVideoResult.Found) return cachedResult
        lookupAuthoritative(song, generation).getOrNull()?.let { counterpart ->
            val type = counterpart.targetMusicVideoType
            if (counterpart.targetVideoId != song.id && acceptsMusicVideoType(type)) {
                val result =
                    MusicVideoResult.Found(
                        videoId = counterpart.targetVideoId,
                        positionMap = counterpart.positionMap,
                        source = CounterpartResolutionSource.AUTHORITATIVE,
                        targetSong = counterpart.targetSong,
                    )
                cacheResult(song, result, generation)
                return result
            }
        }
        val albumId = song.album?.id ?: songLookup(song.id)?.album?.id
        if (albumId != null) {
            lookupAlbumVideo(song, albumId)?.takeIf { it.id != song.id }?.let { match ->
                val result =
                    MusicVideoResult.Found(
                        videoId = match.id,
                        source = CounterpartResolutionSource.ALBUM_RELEASE,
                        targetSong = match,
                    )
                cacheResult(song, result, generation)
                return result
            }
        }
        cachedResult?.let { return it }

        val result = runLookup(song)
        cacheResult(song, result, generation)
        return result
    }

    private suspend fun lookupAlbumVideo(
        song: SongItem,
        albumId: String,
    ): SongItem? {
        val albumPage =
            try {
                albumLookup(albumId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "album video lookup failed type=${e::class.simpleName ?: "unknown"}")
                null
            } ?: return null

        if (albumPage.songs.isEmpty()) return null

        val cleanSongTitle = MusicVideoMatcher.cleanCoreTitle(song.title)
        val normSongTitle = MusicVideoMatcher.normalizeTitle(song.title)

        val match =
            if (albumPage.songs.size == 1) {
                val single = albumPage.songs.first()
                if (single.id != song.id &&
                    (single.musicVideoType?.contains("OMV", ignoreCase = true) == true || single.isVideoSong)
                ) {
                    single
                } else {
                    null
                }
            } else {
                albumPage.songs.firstOrNull { albumSong ->
                    if (albumSong.id == song.id) return@firstOrNull false
                    val isVideo =
                        albumSong.musicVideoType?.contains("OMV", ignoreCase = true) == true ||
                            albumSong.isVideoSong
                    if (!isVideo) return@firstOrNull false
                    val cleanAlbumTitle = MusicVideoMatcher.cleanCoreTitle(albumSong.title)
                    val normAlbumTitle = MusicVideoMatcher.normalizeTitle(albumSong.title)
                    cleanAlbumTitle == cleanSongTitle ||
                        normAlbumTitle == normSongTitle ||
                        albumSong.title.equals(song.title, ignoreCase = true)
                }
            }

        if (match != null && match.id != song.id) {
            YtLogger.d(TAG, "resolved official music video from album release")
            return match
        }
        return null
    }

    suspend fun resolveMusicTrack(video: SongItem): MusicTrackResult {
        if (!video.canSwitchToAudioTrack) return MusicTrackResult.NotFound
        while (true) {
            val key =
                TrackLookupKey(
                    video.id,
                    video.musicVideoType,
                    video.title,
                    video.artists,
                    video.canonicalTitle,
                    video.canonicalArtists,
                    video.duration,
                    video.endpointParams,
                    trackSession(),
                    BlockedContent.version.value,
                )
            val request = CompletableDeferred<MusicTrackResult>()
            val (cached, pending, generation) =
                cacheMutex.withLock {
                    val now = clock.nowMs()
                    trackCache.entries.removeAll { entry ->
                        val ttlMs = entry.value.second.trackCacheTtlMs()
                        ttlMs == null || now - entry.value.first >= ttlMs || entry.key.session != key.session ||
                            entry.key.contentFilterVersion != key.contentFilterVersion
                    }
                    val cached = trackCache[key]?.second
                    Triple(cached, if (cached != null) request else trackInFlight.getOrPut(key) { request }, cacheGeneration)
                }
            if (pending !== request) {
                try {
                    return pending.await()
                } catch (error: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    cacheMutex.withLock { if (trackInFlight[key] === pending) trackInFlight.remove(key) }
                    continue
                }
            }
            return try {
                val result = cached ?: resolveMusicTrackUncoalesced(video, generation)
                val current =
                    cacheMutex.withLock {
                        val current =
                            if (generation == cacheGeneration && key.session == trackSession() &&
                                key.contentFilterVersion == BlockedContent.version.value
                            ) {
                                result
                            } else {
                                MusicTrackResult.Error
                            }
                        if (cached == null && current.trackCacheTtlMs() != null) {
                            trackCache[key] = clock.nowMs() to current
                            while (trackCache.size > CACHE_MAX_ENTRIES) {
                                trackCache.minByOrNull { it.value.first }?.key?.let(trackCache::remove)
                            }
                        }
                        if (current is MusicTrackResult.Found) {
                            if (current.song.canSwitchToMusicVideo) {
                                // The audio search need not return this video when searched in reverse.
                                cache[buildCacheKey(current.song)] = CacheEntry(video.id, clock.nowMs(), current.positionMap?.reversed())
                                evictExpiredAndOversizedLocked()
                            }
                        }
                        request.complete(current)
                        current
                    }
                if (current is MusicTrackResult.Found) saveCacheToDisk()
                current
            } catch (error: CancellationException) {
                request.completeExceptionally(error)
                throw error
            } catch (error: Exception) {
                YtLogger.w(TAG, "music track lookup failed type=${error::class.simpleName ?: "unknown"}")
                request.complete(MusicTrackResult.Error)
                MusicTrackResult.Error
            } finally {
                withContext(NonCancellable) {
                    cacheMutex.withLock { if (trackInFlight[key] === request) trackInFlight.remove(key) }
                }
            }
        }
    }

    private fun trackSession(): List<String> =
        listOf(
            settings.innerTubeCookie,
            settings.dataSyncId,
            settings.innerTubeAuthUser,
            settings.contentLanguage,
            settings.contentCountry,
            settings.lastResolvedContentLanguage,
            settings.lastResolvedContentCountry,
        )

    private suspend fun resolveMusicTrackUncoalesced(
        video: SongItem,
        generation: Long,
    ): MusicTrackResult {
        val authoritative = lookupAuthoritative(video, generation)
        var lookupFailed = authoritative.isFailure
        authoritative.getOrNull()?.let { counterpart ->
            val type = counterpart.targetMusicVideoType
            if (counterpart.targetVideoId != video.id && acceptsMusicTrackType(type)) {
                val song =
                    counterpart.targetSong?.takeIf { it.id == counterpart.targetVideoId }
                        ?: try {
                            songLookup(counterpart.targetVideoId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            YtLogger.w(TAG, "counterpart track metadata failed type=${e::class.simpleName ?: "unknown"}")
                            null
                        }
                if (song == null) lookupFailed = true
                if (song != null && song.id == counterpart.targetVideoId && MusicVideoMatcher.hasSameAudioVariant(video, song)) {
                    return MusicTrackResult.Found(
                        song = song,
                        positionMap = counterpart.positionMap,
                        source = CounterpartResolutionSource.AUTHORITATIVE,
                    )
                }
            }
        }
        val page =
            try {
                search(buildTrackSearchQuery(video), SearchFilter.SONG)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "music track search failed type=${e::class.simpleName ?: "unknown"}")
                return MusicTrackResult.Error
            }
        if (page.onlineSearchFailed) return MusicTrackResult.Error
        val match = MusicVideoMatcher.findBestTrackMatch(video, page.items)
        return when {
            match != null && match.id != video.id -> MusicTrackResult.Found(match)
            lookupFailed -> MusicTrackResult.Error
            else -> MusicTrackResult.NotFound
        }
    }

    suspend fun evictMapping(song: SongItem) {
        onEvictCounterpartCache(song.id)
        cacheMutex.withLock {
            cacheGeneration++
            cache.entries.removeAll { it.key == buildCacheKey(song) || it.value.videoId == song.id }
            uncensoredCache.entries.removeAll { it.key == song.id || song.id in it.value.candidateIds }
            cyrillicLyrics.remove(song.id)
            authoritativeCache.remove(song.id)
            localizedSongs.keys.removeAll { it.second == song.id }
            resolvedSongs.remove(song.id)
            trackCache.entries.removeAll {
                it.key.videoId == song.id || (it.value.second as? MusicTrackResult.Found)?.song?.id == song.id
            }
            trackInFlight.keys.filter { it.videoId == song.id }.forEach { key ->
                trackInFlight.remove(key)?.complete(MusicTrackResult.Error)
            }
            inFlight.remove(song.id)?.let { if (!it.isCompleted) it.complete(MusicVideoResult.Error) }
        }
        saveCacheToDisk()
        saveUncensoredCacheToDisk()
    }

    suspend fun getCacheEntryCount(): Int = cacheMutex.withLock { cache.size }

    fun getCacheSizeBytes(): Long {
        val raw = settings.musicVideoCacheJson
        return if (raw.isBlank() || raw == "{}") 0L else raw.encodeToByteArray().size.toLong()
    }

    suspend fun clearCache() {
        onClearCounterpartCache()
        cacheMutex.withLock {
            cacheGeneration++
            cache.clear()
            uncensoredCache.clear()
            authoritativeCache.clear()
            localizedSongs.clear()
            resolvedSongs.clear()
            trackMetadata.clear()
            cyrillicLyrics.clear()
            trackCache.clear()
            trackInFlight.values.forEach { it.complete(MusicTrackResult.Error) }
            trackInFlight.clear()
            inFlight.values.forEach { if (!it.isCompleted) it.complete(MusicVideoResult.Error) }
            inFlight.clear()
            settings.musicVideoCacheJson = "{}"
            settings.uncensoredAudioCacheJson = "{}"
        }
        YtLogger.d(TAG, "media link cache cleared")
    }

    private suspend fun runLookup(item: SongItem): MusicVideoResult {
        val officialPage =
            try {
                search(buildVideoSearchQuery(item, includeOfficial = true), SearchFilter.VIDEO)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "media link search failed type=${e::class.simpleName ?: "unknown"}")
                return MusicVideoResult.Error
            }
        if (officialPage.onlineSearchFailed) return MusicVideoResult.Error
        val officialMatch = MusicVideoMatcher.findBestMatch(item, officialPage.items)
        if (officialMatch != null && isOfficialVideoType(officialMatch.musicVideoType)) {
            return MusicVideoResult.Found(officialMatch.id, targetSong = officialMatch)
        }

        val widePage =
            try {
                search(buildVideoSearchQuery(item, includeOfficial = false), SearchFilter.VIDEO)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "media link search (wide) failed type=${e::class.simpleName ?: "unknown"}")
                return MusicVideoResult.Error
            }
        if (widePage.onlineSearchFailed) return MusicVideoResult.Error
        val wideMatch = MusicVideoMatcher.findBestMatch(item, widePage.items)

        if (wideMatch != null && isOfficialVideoType(wideMatch.musicVideoType)) {
            return MusicVideoResult.Found(wideMatch.id, targetSong = wideMatch)
        }

        val bestMatch =
            officialMatch?.takeIf { acceptsMusicVideoType(it.musicVideoType) }
                ?: wideMatch?.takeIf { acceptsMusicVideoType(it.musicVideoType) }

        return bestMatch?.let { MusicVideoResult.Found(it.id, targetSong = it) } ?: MusicVideoResult.NotFound
    }

    private suspend fun lookupAuthoritative(
        item: SongItem,
        generation: Long,
    ): Result<MusicVideoCounterpart?> {
        cacheMutex
            .withLock {
                evictExpiredAndOversizedLocked()
                authoritativeCache[item.id]?.second
            }?.let { return Result.success(it) }
        val counterpart =
            try {
                counterpartLookup(item)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "authoritative counterpart lookup unavailable type=${e::class.simpleName ?: "unknown"}")
                return Result.failure(e)
            }
        if (counterpart != null) {
            cacheMutex.withLock {
                if (generation == cacheGeneration) {
                    authoritativeCache[item.id] = clock.nowMs() to counterpart
                    evictExpiredAndOversizedLocked()
                }
            }
        }
        return Result.success(counterpart)
    }

    private suspend fun cacheResult(
        item: SongItem,
        result: MusicVideoResult,
        generation: Long,
    ) {
        if (result is MusicVideoResult.Error) return
        val found = result as? MusicVideoResult.Found
        cacheMutex.withLock {
            if (generation != cacheGeneration) return
            cache[buildCacheKey(item)] =
                CacheEntry(
                    videoId = found?.videoId,
                    cachedAtMs = clock.nowMs(),
                    positionMap = found?.positionMap,
                )
            found?.targetSong?.let { song ->
                resolvedSongs.remove(song.id)
                resolvedSongs[song.id] = song
                while (resolvedSongs.size > CACHE_MAX_ENTRIES) {
                    resolvedSongs.remove(resolvedSongs.keys.first())
                }
            }
            evictExpiredAndOversizedLocked()
        }
        saveCacheToDisk()
    }

    private suspend fun cachedMusicVideoResult(item: SongItem): MusicVideoResult? {
        val (cached, cachedSong) =
            cacheMutex.withLock {
                val entry = cache[buildCacheKey(item)]?.takeIf { !isExpired(it) } ?: return null
                entry to entry.videoId?.let(resolvedSongs::get)
            }
        YtLogger.d(TAG, "media link lookup cache hit")
        return cached.videoId?.let { MusicVideoResult.Found(it, cached.positionMap, targetSong = cachedSong) }
            ?: MusicVideoResult.NotFound
    }

    private fun isExpired(entry: CacheEntry): Boolean {
        val ttlMs = if (entry.videoId != null) CACHE_FOUND_TTL_MS else CACHE_NEGATIVE_TTL_MS
        return clock.nowMs() - entry.cachedAtMs > ttlMs
    }

    private fun evictExpiredAndOversizedLocked() {
        val nowMs = clock.nowMs()
        authoritativeCache.entries.removeAll { nowMs - it.value.first > CACHE_FOUND_TTL_MS }
        while (authoritativeCache.size > CACHE_MAX_ENTRIES) {
            authoritativeCache.minByOrNull { it.value.first }?.key?.let(authoritativeCache::remove)
        }
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val ttlMs = if (entry.videoId != null) CACHE_FOUND_TTL_MS else CACHE_NEGATIVE_TTL_MS
            if (nowMs - entry.cachedAtMs > ttlMs) iterator.remove()
        }
        while (cache.size > CACHE_MAX_ENTRIES) {
            val oldestKey = cache.minByOrNull { (_, entry) -> entry.cachedAtMs }?.key ?: return
            cache.remove(oldestKey)
        }
    }

    private suspend fun saveCacheToDisk() {
        try {
            cacheMutex.withLock {
                val map =
                    buildJsonObject {
                        put(CACHE_SCHEMA_KEY, CACHE_SCHEMA_VERSION)
                        for ((key, entry) in cache) {
                            put(key, encodeCacheEntry(entry))
                        }
                    }
                settings.musicVideoCacheJson = json.encodeToString(JsonObject(map))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            YtLogger.w(TAG, "failed to persist media link cache (${e::class.simpleName})")
        }
    }

    private fun encodeCacheEntry(entry: CacheEntry): JsonElement =
        buildJsonObject {
            put("v", entry.videoId?.let(::JsonPrimitive) ?: JsonNull)
            put("t", entry.cachedAtMs)
            entry.positionMap?.let { put("p", json.encodeToJsonElement(it)) }
        }

    private suspend fun cachedUncensoredCandidates(
        track: SongItem,
        duration: Long,
    ): List<SongItem>? {
        val entry =
            cacheMutex.withLock {
                evictExpiredUncensoredLocked()
                uncensoredCache[track.id]
            } ?: return null
        if (entry.candidateIds.isEmpty()) return emptyList()
        return entry.candidateIds.map { candidateId ->
            cacheMutex.withLock { resolvedSongs[candidateId] }
                ?: track.copy(id = candidateId, duration = duration, musicVideoType = "MUSIC_VIDEO_TYPE_UGC")
        }
    }

    private suspend fun cacheUncensoredCandidates(
        songId: String,
        candidates: List<SongItem>,
        generation: Long,
    ) {
        cacheMutex.withLock {
            if (generation != cacheGeneration) return
            uncensoredCache[songId] = UncensoredCacheEntry(candidates.map { it.id }, clock.nowMs())
            for (candidate in candidates) {
                resolvedSongs.remove(candidate.id)
                resolvedSongs[candidate.id] = candidate
                while (resolvedSongs.size > CACHE_MAX_ENTRIES) {
                    resolvedSongs.remove(resolvedSongs.keys.first())
                }
            }
            evictExpiredUncensoredLocked()
        }
        saveUncensoredCacheToDisk()
    }

    private fun evictExpiredUncensoredLocked() {
        val nowMs = clock.nowMs()
        val iterator = uncensoredCache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val ttlMs = if (entry.candidateIds.isNotEmpty()) UNCENSORED_CACHE_FOUND_TTL_MS else UNCENSORED_CACHE_NEGATIVE_TTL_MS
            if (nowMs - entry.cachedAtMs > ttlMs) iterator.remove()
        }
        while (uncensoredCache.size > CACHE_MAX_ENTRIES) {
            val oldestKey = uncensoredCache.minByOrNull { (_, entry) -> entry.cachedAtMs }?.key ?: return
            uncensoredCache.remove(oldestKey)
        }
    }

    private suspend fun saveUncensoredCacheToDisk() {
        try {
            cacheMutex.withLock {
                val map =
                    buildJsonObject {
                        put(CACHE_SCHEMA_KEY, UNCENSORED_CACHE_SCHEMA_VERSION)
                        for ((key, entry) in uncensoredCache) {
                            put(
                                key,
                                buildJsonObject {
                                    put("ids", JsonArray(entry.candidateIds.map(::JsonPrimitive)))
                                    put("t", entry.cachedAtMs)
                                },
                            )
                        }
                    }
                settings.uncensoredAudioCacheJson = json.encodeToString(JsonObject(map))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            YtLogger.w(TAG, "failed to persist uncensored audio cache (${e::class.simpleName})")
        }
    }

    private fun loadUncensoredCacheFromDisk() {
        try {
            val raw = settings.uncensoredAudioCacheJson
            if (raw.isBlank() || raw == "{}") return
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj[CACHE_SCHEMA_KEY]?.jsonPrimitive?.contentOrNull != UNCENSORED_CACHE_SCHEMA_VERSION) {
                settings.uncensoredAudioCacheJson = "{}"
                return
            }
            for ((key, value) in obj) {
                if (key == CACHE_SCHEMA_KEY) continue
                val entryObj = value as? JsonObject ?: continue
                val ids =
                    entryObj["ids"]
                        ?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
                        .orEmpty()
                val cachedAtMs = entryObj["t"]?.jsonPrimitive?.longOrNull ?: 0L
                uncensoredCache[key] = UncensoredCacheEntry(ids, cachedAtMs)
            }
            evictExpiredUncensoredLocked()
        } catch (e: Exception) {
            YtLogger.w(TAG, "failed to load uncensored audio cache (${e::class.simpleName})")
        }
    }

    private fun loadCacheFromDisk() {
        try {
            val raw = settings.musicVideoCacheJson
            if (raw.isBlank() || raw == "{}") return
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj[CACHE_SCHEMA_KEY]?.jsonPrimitive?.contentOrNull != CACHE_SCHEMA_VERSION) {
                settings.musicVideoCacheJson = "{}"
                return
            }
            for ((key, value) in obj) {
                if (key == CACHE_SCHEMA_KEY) continue
                cache[key] = decodeCacheEntry(value)
            }
            evictExpiredAndOversizedLocked()
            YtLogger.d(TAG, "loaded ${cache.size} music video cache entries")
        } catch (e: Exception) {
            YtLogger.w(TAG, "failed to load music video cache (${e::class.simpleName})")
        }
    }

    private fun decodeCacheEntry(value: JsonElement): CacheEntry {
        val obj = (value as? JsonObject) ?: return CacheEntry(videoId = null, cachedAtMs = 0L)
        val videoId =
            obj["v"]?.let { stored ->
                (stored as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: runCatching { json.decodeFromJsonElement(SongItem.serializer(), stored).id }.getOrNull()
            }
        val cachedAtMs = obj["t"]?.jsonPrimitive?.longOrNull ?: 0L
        val positionMap =
            obj["p"]?.let { runCatching { json.decodeFromJsonElement<CounterpartPositionMap>(it) }.getOrNull() }
        return CacheEntry(videoId = videoId, cachedAtMs = cachedAtMs, positionMap = positionMap)
    }

    private fun buildVideoSearchQuery(
        song: SongItem,
        includeOfficial: Boolean,
    ): String {
        val artists = song.artists.map { it.name.trim() }.filter { it.isNotBlank() }
        val artistPart =
            when {
                artists.isEmpty() -> ""
                artists.size == 1 -> artists[0]
                else -> artists.take(2).joinToString(" ")
            }
        val cleanTitle = song.title.trim()
        val base = if (artistPart.isBlank()) cleanTitle else "$cleanTitle $artistPart"
        return if (includeOfficial) "$base official video" else base
    }

    private fun buildCacheKey(item: SongItem): String {
        val artists =
            item.artists
                .map { MusicVideoMatcher.normalizeName(it.name) }
                .filter { it.isNotBlank() }
                .sorted()
        val artistPart = if (artists.isEmpty()) "" else artists.joinToString(",")
        return "v:${item.id}|$artistPart|${MusicVideoMatcher.normalizeTitle(item.title)}"
    }

    private fun buildTrackSearchQuery(video: SongItem): String {
        val artist = video.artists.firstOrNull()?.name
        return listOf(video.title.trim(), artist?.trim()).filterNot { it.isNullOrBlank() }.joinToString(" ")
    }

    private fun Clock.nowMs(): Long = now().toEpochMilliseconds()

    // A missing counterpart is stable long enough to cache, a failed lookup is not.
    private fun MusicTrackResult.trackCacheTtlMs(): Long? =
        when (this) {
            is MusicTrackResult.Found -> TRACK_CACHE_TTL_MS
            MusicTrackResult.NotFound -> TRACK_NOT_FOUND_TTL_MS
            MusicTrackResult.Error -> null
        }

    companion object {
        private const val TAG = "MusicVideoResolver"
        private const val CACHE_FOUND_TTL_MS = 30L * 24 * 60 * 60 * 1000
        private const val CACHE_NEGATIVE_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val CACHE_MAX_ENTRIES = 200
        private const val LOCALIZED_METADATA_TIMEOUT_MS = 2_000L
        private const val UNCENSORED_LOOKUP_DEFAULT_TIMEOUT_MS = 5_000L
        private const val WEB_SEARCH_TIMEOUT_MS = 2_500L
        private const val WEB_VERIFICATION_TIMEOUT_MS = 1_800L
        private const val MAX_DUPLICATE_LOOKUPS = 3
        private const val MAX_WEB_VERIFICATIONS = 4
        private const val MAX_UNCENSORED_CANDIDATES = 3
        private const val UNCENSORED_VERSION_MAX_DURATION_DIFF_SECONDS = 3L
        private const val UNCENSORED_CACHE_FOUND_TTL_MS = 14L * 24 * 60 * 60 * 1000
        private const val UNCENSORED_CACHE_NEGATIVE_TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val UNCENSORED_CACHE_SCHEMA_VERSION = "1"
        private const val TRACK_CACHE_TTL_MS = 5L * 60 * 1000
        private const val TRACK_NOT_FOUND_TTL_MS = 7L * 24 * 60 * 60 * 1000
        private const val CACHE_SCHEMA_KEY = "_schema"
        private const val CACHE_SCHEMA_VERSION = "3"
    }
}
