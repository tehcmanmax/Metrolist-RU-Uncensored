package com.metrolist.shared.api.musicvideo

import com.metrolist.shared.api.YouTubeWebVideoCandidate
import com.metrolist.shared.model.SongItem
import kotlin.math.abs

enum class UncensoredCandidateTier(
    val rank: Int,
) {
    OFFICIAL_MUSIC_VIDEO(4),
    OFFICIAL_ARTIST_CHANNEL(3),
    EXPLICIT_UNCENSORED_UPLOAD(2),
    GENERAL_UPLOAD(1),
}

data class RankedUncensoredCandidate(
    val candidate: YouTubeWebVideoCandidate,
    val tier: UncensoredCandidateTier,
    val score: Int,
    val durationDiffSeconds: Long,
)

object UncensoredAudioMatcher {
    private const val MAX_DURATION_DIFF_SECONDS = 3L
    private const val SHORT_TITLE_MAX_CHARS = 4
    private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{N}]+")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SEGMENT_SPLIT_REGEX = Regex("""\s+[-–—~|/•]\s+|\s*[:|/•]\s*|\s*//\s*""")
    private val ARTIST_PREFIX_SEPARATOR = Regex("""^(?:\s*:\s*|\s+[-–—~|/•]\s*|\s*[/|•]\s*)""")

    private val RU_REJECT_PHRASES =
        listOf(
            "без мата",
            "без матов",
            "без матершины",
            "без нецензурной лексики",
            "без ругани",
            "с цензурой",
            "под цензурой",
            "зацензурено",
            "запикано",
            "чистая версия",
            "радиоверсия",
            "радио версия",
            "для радио",
            "кавер",
            "кавер версия",
            "ии кавер",
            "нейрокавер",
            "нейро кавер",
            "нейросеть",
            "пародия",
            "ремикс",
            "ремикс версия",
            "микс",
            "мэшап",
            "мешап",
            "минус",
            "минусовка",
            "инструментал",
            "караоке",
            "акапелла",
            "акустика",
            "акустическая версия",
            "лайв",
            "концерт",
            "вживую",
            "живое исполнение",
            "ускорено",
            "ускоренная версия",
            "замедлено",
            "замедленная версия",
            "реверб",
            "бас буст",
            "нарезка",
            "отрывок",
            "тизер",
            "сниппет",
            "реакция",
            "разбор",
            "урок",
            "сборник",
            "часовая версия",
            "зациклено",
        )

    private val EN_REJECT_PHRASES =
        listOf(
            "clean",
            "clean edit",
            "clean version",
            "censored",
            "radio edit",
            "radio version",
            "family friendly",
            "no profanity",
            "no swearing",
            "no explicit lyrics",
            "non explicit",
            "not explicit",
            "not uncensored",
            "cover",
            "ai cover",
            "ai generated",
            "remix",
            "mix",
            "mashup",
            "mash up",
            "medley",
            "karaoke",
            "instrumental",
            "backing track",
            "minus one",
            "acapella",
            "a cappella",
            "tribute",
            "parody",
            "reaction",
            "tutorial",
            "piano tutorial",
            "guitar tutorial",
            "how to play",
            "lesson",
            "fan made",
            "fanmade",
            "slowed",
            "sped up",
            "spedup",
            "speed up",
            "speedup",
            "nightcore",
            "8d audio",
            "8d",
            "gameplay",
            "walkthrough",
            "teaser",
            "trailer",
            "behind the scenes",
            "synthesia",
            "reverb",
            "bass boosted",
            "live",
            "concert",
            "acoustic",
            "loop",
            "extended",
            "remaster",
            "remastered",
            "remake",
            "rerecorded",
            "re recorded",
            "snippet",
            "shorts",
            "compilation",
            "1 hour",
            "10 hours",
        )

    private val POSITIVE_PHRASES =
        listOf(
            "без цензуры",
            "без купюр",
            "с матом",
            "с матами",
            "нецензурная версия",
            "без запикивания",
            "без цензурирования",
            "нецензурный оригинал",
            "uncensored",
            "un censored",
            "explicit",
            "explicit version",
            "explicit lyrics",
            "dirty version",
            "dirty edit",
            "no censorship",
            "without censorship",
            "unedited explicit",
        )

    private val NEUTRAL_DECORATOR_PHRASES =
        listOf(
            "official music video",
            "official audio",
            "official video",
            "official",
            "audio",
            "video",
            "аудио",
            "официальное аудио",
            "официальный клип",
            "клип",
            "оригинал",
            "original",
            "lyrics",
            "текст",
            "flac",
            "hq",
            "hd",
            "4k",
            "1080p",
        )

    private data class VocabularyPhrase(
        val tokens: List<String>,
        val kind: PhraseKind,
    )

    private enum class PhraseKind {
        REJECT,
        POSITIVE,
    }

    private val rejectTokenPhrases: List<List<String>> =
        (RU_REJECT_PHRASES + EN_REJECT_PHRASES)
            .map(::tokenize)
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.size }

    private val positiveTokenPhrases: List<List<String>> =
        POSITIVE_PHRASES
            .map(::tokenize)
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.size }

    private val neutralDecoratorPhrases: List<List<String>> =
        NEUTRAL_DECORATOR_PHRASES
            .map(::tokenize)
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.size }

    // Match longest phrases first so "un censored" beats "censored" and "non explicit" beats "explicit".
    private val combinedPolicyPhrases: List<VocabularyPhrase> =
        (
            rejectTokenPhrases.map { VocabularyPhrase(it, PhraseKind.REJECT) } +
                positiveTokenPhrases.map { VocabularyPhrase(it, PhraseKind.POSITIVE) }
        ).sortedWith(compareByDescending<VocabularyPhrase> { it.tokens.size }.thenBy { it.kind == PhraseKind.POSITIVE })

    fun normalize(text: String): String =
        text
            .lowercase()
            .replace('ё', 'е')
            .replace(NON_WORD_REGEX, " ")
            .replace(WHITESPACE_REGEX, " ")
            .trim()

    internal fun tokenize(text: String): List<String> = normalize(text).split(' ').filter { it.isNotEmpty() }

    fun rankCandidates(
        track: SongItem,
        trackDurationSeconds: Long,
        candidates: List<YouTubeWebVideoCandidate>,
        allowGeneralUploads: Boolean = true,
    ): List<RankedUncensoredCandidate> {
        if (trackDurationSeconds <= 0L) return emptyList()
        val trackTitleTokens = tokenize(track.title)
        if (trackTitleTokens.isEmpty()) return emptyList()
        val trackNormalizedTitle = trackTitleTokens.joinToString(" ")
        val isShortTitle = trackNormalizedTitle.length <= SHORT_TITLE_MAX_CHARS
        val trackOwnRejectPhrases = extractPolicyMatches(trackTitleTokens).rejected
        val trackArtistIds = track.artists.mapNotNull { it.id?.takeIf(String::isNotBlank) }.toSet()
        val trackArtistTokens = track.artists.map { tokenize(it.name) }.filter { it.isNotEmpty() }
        val trackArtistNames = track.artists.map { it.name.trim() }.filter { it.isNotEmpty() }

        return candidates
            .asSequence()
            .mapNotNull { candidate ->
                evaluateCandidate(
                    track = track,
                    trackDurationSeconds = trackDurationSeconds,
                    trackTitleTokens = trackTitleTokens,
                    trackNormalizedTitle = trackNormalizedTitle,
                    isShortTitle = isShortTitle,
                    trackOwnRejectPhrases = trackOwnRejectPhrases,
                    trackArtistIds = trackArtistIds,
                    trackArtistTokens = trackArtistTokens,
                    trackArtistNames = trackArtistNames,
                    candidate = candidate,
                    allowGeneralUploads = allowGeneralUploads,
                )
            }.sortedWith(
                compareByDescending<RankedUncensoredCandidate> { it.tier.rank }
                    .thenByDescending { it.score }
                    .thenBy { it.durationDiffSeconds },
            ).distinctBy { it.candidate.videoId }
            .toList()
    }

    private fun evaluateCandidate(
        track: SongItem,
        trackDurationSeconds: Long,
        trackTitleTokens: List<String>,
        trackNormalizedTitle: String,
        isShortTitle: Boolean,
        trackOwnRejectPhrases: Set<List<String>>,
        trackArtistIds: Set<String>,
        trackArtistTokens: List<List<String>>,
        trackArtistNames: List<String>,
        candidate: YouTubeWebVideoCandidate,
        allowGeneralUploads: Boolean,
    ): RankedUncensoredCandidate? {
        if (candidate.videoId.isBlank() || candidate.videoId == track.id) return null
        if (candidate.isLive || candidate.isShort || candidate.isTopicChannel) return null
        val duration = candidate.durationSeconds?.takeIf { it > 0L } ?: return null
        val durationDiff = abs(duration - trackDurationSeconds)
        if (durationDiff > MAX_DURATION_DIFF_SECONDS) return null

        val candidateTitleTokens = tokenize(candidate.title)
        val ownerTokens = tokenize(candidate.ownerName)
        if (candidateTitleTokens.isEmpty()) return null

        val titlePolicy = extractPolicyMatches(candidateTitleTokens)
        val ownerPolicy = extractPolicyMatches(ownerTokens)
        val newRejections = (titlePolicy.rejected + ownerPolicy.rejected) - trackOwnRejectPhrases
        if (newRejections.isNotEmpty()) return null

        val hasPositiveUncensored = titlePolicy.positive.isNotEmpty() || ownerPolicy.positive.isNotEmpty()

        val artistMatch =
            matchesArtist(
                candidate = candidate,
                candidateTitleTokens = candidateTitleTokens,
                ownerTokens = ownerTokens,
                trackArtistIds = trackArtistIds,
                trackArtistTokens = trackArtistTokens,
            )
        if (trackArtistTokens.isNotEmpty() && !artistMatch) return null

        val titleMatch =
            matchesTitle(
                rawCandidateTitle = candidate.title,
                trackTitleTokens = trackTitleTokens,
                trackNormalizedTitle = trackNormalizedTitle,
                isShortTitle = isShortTitle,
                trackArtistNames = trackArtistNames,
                trackArtistTokens = trackArtistTokens,
            )
        if (!titleMatch) return null

        val tier =
            when {
                candidate.isOfficialArtistChannel -> UncensoredCandidateTier.OFFICIAL_ARTIST_CHANNEL
                hasPositiveUncensored -> UncensoredCandidateTier.EXPLICIT_UNCENSORED_UPLOAD
                allowGeneralUploads -> UncensoredCandidateTier.GENERAL_UPLOAD
                else -> return null
            }

        var score = tier.rank * 100
        score += (MAX_DURATION_DIFF_SECONDS - durationDiff).toInt() * 10
        if (hasPositiveUncensored) score += 25
        if (candidate.ownerChannelId != null && candidate.ownerChannelId in trackArtistIds) score += 20
        if (trackArtistTokens.any { containsSubsequence(ownerTokens, it) }) score += 10

        return RankedUncensoredCandidate(
            candidate = candidate,
            tier = tier,
            score = score,
            durationDiffSeconds = durationDiff,
        )
    }

    private fun matchesArtist(
        candidate: YouTubeWebVideoCandidate,
        candidateTitleTokens: List<String>,
        ownerTokens: List<String>,
        trackArtistIds: Set<String>,
        trackArtistTokens: List<List<String>>,
    ): Boolean {
        if (candidate.ownerChannelId != null && candidate.ownerChannelId in trackArtistIds) return true
        return trackArtistTokens.any { artistTokens ->
            containsSubsequence(ownerTokens, artistTokens) || containsSubsequence(candidateTitleTokens, artistTokens)
        }
    }

    private fun matchesTitle(
        rawCandidateTitle: String,
        trackTitleTokens: List<String>,
        trackNormalizedTitle: String,
        isShortTitle: Boolean,
        trackArtistNames: List<String>,
        trackArtistTokens: List<List<String>>,
    ): Boolean {
        val stripped = stripArtistPrefix(rawCandidateTitle, trackArtistNames)
        val segments = splitSegments(rawCandidateTitle)

        if (isShortTitle) {
            val cleanedStripped = removeDecoratorsAndPolicy(tokenize(stripped), trackTitleTokens, trackArtistTokens)
            if (cleanedStripped == trackTitleTokens) return true
            // Multi-song mashups or medleys separated by "/" or "-" (e.g. "Як 2 / Похвастаться") must be rejected.
            val nonArtistSegments =
                segments
                    .map { removeDecoratorsAndPolicy(tokenize(it), trackTitleTokens, trackArtistTokens) }
                    .filter { it.isNotEmpty() && !isArtistSegment(it, trackArtistTokens) }
            return nonArtistSegments.size == 1 && nonArtistSegments.single() == trackTitleTokens
        }

        val strippedCore = removeDecoratorsAndPolicy(tokenize(stripped), trackTitleTokens, trackArtistTokens)
        if (strippedCore == trackTitleTokens) return true

        val nonArtistSegments =
            segments
                .map { removeDecoratorsAndPolicy(tokenize(it), trackTitleTokens, trackArtistTokens) }
                .filter { it.isNotEmpty() && !isArtistSegment(it, trackArtistTokens) }
        if (nonArtistSegments.size == 1 && nonArtistSegments.single() == trackTitleTokens) return true

        val fullTokens = removeDecoratorsAndPolicy(tokenize(rawCandidateTitle), trackTitleTokens, trackArtistTokens)
        if (fullTokens == trackTitleTokens) return true
        if (containsSubsequence(strippedCore, trackTitleTokens)) {
            val remainder = removeSubsequenceOnce(strippedCore, trackTitleTokens)
            val remainingWithoutArtists = removeArtistTokens(remainder, trackArtistTokens)
            if (remainingWithoutArtists.isEmpty()) return true
        }
        return normalize(stripped) == trackNormalizedTitle
    }

    private fun stripArtistPrefix(
        title: String,
        artistNames: List<String>,
    ): String {
        val trimmed = title.trim()
        for (artist in artistNames) {
            if (artist.isBlank()) continue
            val normTitle = normalize(trimmed)
            val normArtist = normalize(artist)
            if (normArtist.isEmpty() || !normTitle.startsWith(normArtist)) continue
            val rawPrefix =
                Regex("^${Regex.escape(artist)}", RegexOption.IGNORE_CASE)
                    .find(trimmed)
            val after =
                if (rawPrefix != null) {
                    trimmed.substring(rawPrefix.range.last + 1).trimStart()
                } else {
                    trimmed.drop(artist.length).trimStart()
                }
            val sep = ARTIST_PREFIX_SEPARATOR.find(after)
            if (sep != null) {
                return after.substring(sep.range.last + 1).trim()
            }
        }
        return trimmed
    }

    private fun splitSegments(title: String): List<String> = title.split(SEGMENT_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }

    private fun isArtistSegment(
        segmentTokens: List<String>,
        trackArtistTokens: List<List<String>>,
    ): Boolean {
        val withoutArtists = removeArtistTokens(segmentTokens, trackArtistTokens)
        return withoutArtists.all { it in ARTIST_JOINERS }
    }

    private fun removeDecoratorsAndPolicy(
        tokens: List<String>,
        trackTitleTokens: List<String>,
        trackArtistTokens: List<List<String>>,
    ): List<String> {
        val phrasesToStrip =
            (positiveTokenPhrases + neutralDecoratorPhrases)
                .filterNot { phrase -> containsSubsequence(trackTitleTokens, phrase) }
                .sortedByDescending { it.size }
        val result = tokens.toMutableList()
        for (phrase in phrasesToStrip) {
            var index = indexOfSubsequence(result, phrase)
            while (index >= 0) {
                repeat(phrase.size) { result.removeAt(index) }
                index = indexOfSubsequence(result, phrase)
            }
        }
        return removeArtistTokensIfOutsideTitle(result, trackTitleTokens, trackArtistTokens)
    }

    private fun removeArtistTokensIfOutsideTitle(
        tokens: List<String>,
        trackTitleTokens: List<String>,
        trackArtistTokens: List<List<String>>,
    ): List<String> {
        if (tokens == trackTitleTokens) return tokens
        val filtered = removeArtistTokens(tokens, trackArtistTokens.filterNot { containsSubsequence(trackTitleTokens, it) })
        return filtered.ifEmpty { tokens }
    }

    private fun removeArtistTokens(
        tokens: List<String>,
        artistTokenLists: List<List<String>>,
    ): List<String> {
        val result = tokens.toMutableList()
        for (artist in artistTokenLists.sortedByDescending { it.size }) {
            if (artist.isEmpty()) continue
            var index = indexOfSubsequence(result, artist)
            while (index >= 0) {
                repeat(artist.size) { result.removeAt(index) }
                index = indexOfSubsequence(result, artist)
            }
        }
        return result.filterNot { it in ARTIST_JOINERS && result.size > 1 }
    }

    private data class PolicyMatchResult(
        val rejected: Set<List<String>>,
        val positive: Set<List<String>>,
    )

    private fun extractPolicyMatches(tokens: List<String>): PolicyMatchResult {
        if (tokens.isEmpty()) return PolicyMatchResult(emptySet(), emptySet())
        val consumed = BooleanArray(tokens.size)
        val rejected = mutableSetOf<List<String>>()
        val positive = mutableSetOf<List<String>>()
        for (phrase in combinedPolicyPhrases) {
            val len = phrase.tokens.size
            if (len > tokens.size) continue
            var i = 0
            while (i <= tokens.size - len) {
                var overlaps = false
                for (k in 0 until len) {
                    if (consumed[i + k]) {
                        overlaps = true
                        break
                    }
                }
                if (!overlaps && matchesAt(tokens, phrase.tokens, i)) {
                    for (k in 0 until len) consumed[i + k] = true
                    when (phrase.kind) {
                        PhraseKind.REJECT -> rejected += phrase.tokens
                        PhraseKind.POSITIVE -> positive += phrase.tokens
                    }
                    i += len
                } else {
                    i++
                }
            }
        }
        return PolicyMatchResult(rejected, positive)
    }

    private fun containsSubsequence(
        haystack: List<String>,
        needle: List<String>,
    ): Boolean = indexOfSubsequence(haystack, needle) >= 0

    private fun indexOfSubsequence(
        haystack: List<String>,
        needle: List<String>,
    ): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (i in 0..haystack.size - needle.size) {
            if (matchesAt(haystack, needle, i)) return i
        }
        return -1
    }

    private fun removeSubsequenceOnce(
        haystack: List<String>,
        needle: List<String>,
    ): List<String> {
        val index = indexOfSubsequence(haystack, needle)
        if (index < 0) return haystack
        return haystack.take(index) + haystack.drop(index + needle.size)
    }

    private fun matchesAt(
        haystack: List<String>,
        needle: List<String>,
        offset: Int,
    ): Boolean {
        for (k in needle.indices) {
            if (haystack[offset + k] != needle[k]) return false
        }
        return true
    }

    private val ARTIST_JOINERS = setOf("feat", "ft", "featuring", "x", "and", "и", "при", "уч")
}
