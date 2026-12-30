package com.metrolist.shared.api

import com.metrolist.shared.api.YouTubeResponseParser.runText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class YouTubeWebVideoCandidate(
    val videoId: String,
    val title: String,
    val ownerName: String,
    val ownerChannelId: String? = null,
    val durationSeconds: Long? = null,
    val isOfficialArtistChannel: Boolean = false,
    val isTopicChannel: Boolean = false,
    val isLive: Boolean = false,
    val isShort: Boolean = false,
    val publishedTimeText: String? = null,
    val viewCountText: String? = null,
)

internal fun parseYouTubeWebVideoSearchResponse(response: JsonObject): List<YouTubeWebVideoCandidate> {
    val sections =
        response["contents"]
            ?.jsonObject
            ?.get("twoColumnSearchResultsRenderer")
            ?.jsonObject
            ?.get("primaryContents")
            ?.jsonObject
            ?.get("sectionListRenderer")
            ?.jsonObject
            ?.get("contents")
            ?.jsonArray
            ?: return emptyList()

    val results = mutableListOf<YouTubeWebVideoCandidate>()
    val seenIds = mutableSetOf<String>()
    for (section in sections) {
        val itemContents =
            (section as? JsonObject)
                ?.get("itemSectionRenderer")
                ?.let { it as? JsonObject }
                ?.get("contents")
                ?.let { it as? JsonArray }
                ?: continue
        for (entry in itemContents) {
            val renderer = (entry as? JsonObject)?.get("videoRenderer") as? JsonObject ?: continue
            val candidate = parseVideoRenderer(renderer) ?: continue
            if (seenIds.add(candidate.videoId)) {
                results += candidate
            }
        }
    }
    return results
}

private fun parseVideoRenderer(renderer: JsonObject): YouTubeWebVideoCandidate? {
    val videoId =
        renderer["videoId"]
            ?.jsonPrimitive
            ?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
    val title = renderer.textField("title").orEmpty().trim()
    if (title.isEmpty()) return null

    val ownerObj = renderer["ownerText"] as? JsonObject
    val ownerName = ownerObj?.textFieldDirect().orEmpty().trim()
    val ownerChannelId =
        ownerObj
            ?.get("runs")
            ?.let { it as? JsonArray }
            ?.firstOrNull()
            ?.let { it as? JsonObject }
            ?.get("navigationEndpoint")
            ?.let { it as? JsonObject }
            ?.get("browseEndpoint")
            ?.let { it as? JsonObject }
            ?.get("browseId")
            ?.jsonPrimitive
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    val durationText = renderer.textField("lengthText")
    val durationSeconds = parseDurationSeconds(durationText)
    val isOfficialArtistChannel = renderer.hasBadgeStyle("ownerBadges", "BADGE_STYLE_TYPE_VERIFIED_ARTIST")
    val isTopicChannel = ownerName.endsWith(" - Topic", ignoreCase = true)
    val isLive =
        renderer.hasBadgeStyle("badges", "BADGE_STYLE_TYPE_LIVE_NOW") ||
            renderer.hasBadgeIcon("badges", "LIVE")

    val nav = renderer["navigationEndpoint"] as? JsonObject
    val webMetadata =
        nav
            ?.get("commandMetadata")
            ?.let { it as? JsonObject }
            ?.get("webCommandMetadata")
            ?.let { it as? JsonObject }
    val pageType = webMetadata?.get("webPageType")?.jsonPrimitive?.contentOrNull
    val navUrl = webMetadata?.get("url")?.jsonPrimitive?.contentOrNull
    val isShort =
        nav?.containsKey("reelWatchEndpoint") == true ||
            pageType == "WEB_PAGE_TYPE_SHORTS" ||
            navUrl?.startsWith("/shorts/") == true

    return YouTubeWebVideoCandidate(
        videoId = videoId,
        title = title,
        ownerName = ownerName,
        ownerChannelId = ownerChannelId,
        durationSeconds = durationSeconds,
        isOfficialArtistChannel = isOfficialArtistChannel,
        isTopicChannel = isTopicChannel,
        isLive = isLive,
        isShort = isShort,
        publishedTimeText = renderer.textField("publishedTimeText")?.takeIf { it.isNotBlank() },
        viewCountText = renderer.textField("viewCountText")?.takeIf { it.isNotBlank() },
    )
}

private fun JsonObject.textField(key: String): String? = (this[key] as? JsonObject)?.textFieldDirect()

private fun JsonObject.textFieldDirect(): String? =
    this["simpleText"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        ?: runText()?.takeIf { it.isNotBlank() }

private fun JsonObject.hasBadgeStyle(
    field: String,
    expectedStyle: String,
): Boolean {
    val badges = this[field] as? JsonArray ?: return false
    return badges.any { badge ->
        (badge as? JsonObject)
            ?.get("metadataBadgeRenderer")
            ?.let { it as? JsonObject }
            ?.get("style")
            ?.jsonPrimitive
            ?.contentOrNull == expectedStyle
    }
}

private fun JsonObject.hasBadgeIcon(
    field: String,
    expectedIcon: String,
): Boolean {
    val badges = this[field] as? JsonArray ?: return false
    return badges.any { badge ->
        (badge as? JsonObject)
            ?.get("metadataBadgeRenderer")
            ?.let { it as? JsonObject }
            ?.get("icon")
            ?.let { it as? JsonObject }
            ?.get("iconType")
            ?.jsonPrimitive
            ?.contentOrNull == expectedIcon
    }
}
