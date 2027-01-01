package io.github.kevin77688.uvd.extractor.x

import android.util.Log
import io.github.kevin77688.uvd.R
import io.github.kevin77688.uvd.core.Http
import io.github.kevin77688.uvd.core.HttpStatusException
import io.github.kevin77688.uvd.core.UserException
import io.github.kevin77688.uvd.extractor.Extraction
import io.github.kevin77688.uvd.extractor.Extractor
import io.github.kevin77688.uvd.extractor.LinkFinder
import io.github.kevin77688.uvd.extractor.MediaItem
import io.github.kevin77688.uvd.extractor.MediaSource
import io.github.kevin77688.uvd.extractor.MediaType
import io.github.kevin77688.uvd.extractor.Platform
import org.json.JSONException
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Public posts on X (Twitter) without an account, read the way x.com itself does for logged-out
 * visitors: get a guest token, then ask the web API for one post by its id.
 *
 * Videos and GIFs use the progressive MP4 with the highest bitrate (the HLS variant is ignored);
 * photos use the original upload. Protected and age-restricted posts need a login and are refused.
 * Unofficial: if X changes its web API, this is the only file that needs fixing. Every feature the
 * server expects must be listed; a retired [QUERY_ID] answers 404, a missing feature 400.
 */
object XExtractor : Extractor {
    override val platform = Platform.X

    private const val TAG = "UVD"

    /** Identifies X's own web client. It is public and the same for every visitor: not a secret or an account. */
    private const val WEB_CLIENT =
        "AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D" +
            "1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"
    private const val QUERY_ID = "qxWQxcMLiTPcavz9Qy5hwQ"

    private val FEATURES_ON = listOf(
        "profile_label_improvements_pcf_label_in_post_enabled",
        "rweb_tipjar_consumption_enabled",
        "creator_subscriptions_tweet_preview_api_enabled",
        "responsive_web_graphql_timeline_navigation_enabled",
        "communities_web_enable_tweet_community_results_fetch",
        "c9s_tweet_anatomy_moderator_badge_enabled",
        "responsive_web_grok_analyze_post_followups_enabled",
        "responsive_web_jetfuel_frame",
        "responsive_web_grok_share_attachment_enabled",
        "articles_preview_enabled",
        "responsive_web_edit_tweet_api_enabled",
        "graphql_is_translatable_rweb_tweet_is_translatable_enabled",
        "view_counts_everywhere_api_enabled",
        "longform_notetweets_consumption_enabled",
        "responsive_web_twitter_article_tweet_consumption_enabled",
        "responsive_web_grok_analysis_button_from_backend",
        "freedom_of_speech_not_reach_fetch_enabled",
        "standardized_nudges_misinfo",
        "tweet_with_visibility_results_prefer_gql_limited_actions_policy_enabled",
        "longform_notetweets_rich_text_read_enabled",
        "longform_notetweets_inline_media_enabled",
        "responsive_web_grok_image_annotation_enabled",
        "responsive_web_grok_imagine_annotation_enabled",
    )
    private val FEATURES_OFF = listOf(
        "payments_enabled",
        "rweb_xchat_enabled",
        "verified_phone_label_enabled",
        "responsive_web_graphql_skip_user_profile_image_extensions_enabled",
        "premium_content_api_read_enabled",
        "responsive_web_grok_analyze_button_fetch_trends_enabled",
        "tweet_awards_web_tipping_enabled",
        "responsive_web_grok_show_grok_translated_post",
        "creator_subscriptions_quote_tweet_preview_enabled",
        "responsive_web_grok_community_note_auto_translation_is_enabled",
        "responsive_web_enhance_cards_enabled",
    )

    /** `/USER/status/ID` (also `/i/status/ID`), optionally followed by `/photo/1` or `/video/1`. */
    private val postPath = Regex("""^/(?:i/web/status|\w{1,20}/status(?:es)?|statuses|i/videos(?:/tweet)?)/(\d{1,19})(?:/|$)""")

    override fun accept(url: String): String? {
        if (!LinkFinder.hostIs(url, "x.com", "twitter.com")) return null
        return postPath.find(LinkFinder.path(url))?.let { "https://x.com/i/status/${it.groupValues[1]}" }
    }

    override suspend fun extract(url: String): Extraction {
        val id = url.substringAfterLast('/')
        val response = Http.retrying { fetchPost(id) }
        val result = try {
            readMedia(readPost(JSONObject(response)))
        } catch (e: JSONException) {
            Log.w(TAG, "x: unexpected answer", e)
            throw UserException(R.string.err_extract_failed, platform.displayName)
        }
        Log.i(TAG, "x: ${result.items.size} item(s), ${result.unavailable} unavailable")
        return result
    }

    private fun fetchPost(id: String): String = try {
        val client = mapOf("Authorization" to "Bearer $WEB_CLIENT")
        val guest = JSONObject(Http.postEmpty("https://api.x.com/1.1/guest/activate.json", client, Http.DESKTOP_UA))
            .getString("guest_token")
        val variables = JSONObject()
            .put("tweetId", id)
            .put("withCommunity", false)
            .put("includePromotedContent", false)
            .put("withVoice", false)
        val features = JSONObject()
        FEATURES_ON.forEach { features.put(it, true) }
        FEATURES_OFF.forEach { features.put(it, false) }
        val toggles = JSONObject().put("withArticleRichContentState", false)
        Http.getText(
            "https://x.com/i/api/graphql/$QUERY_ID/TweetResultByRestId" +
                "?variables=${encode(variables)}&features=${encode(features)}&fieldToggles=${encode(toggles)}",
            client + ("x-guest-token" to guest),
            Http.DESKTOP_UA,
        )
    } catch (e: HttpStatusException) {
        Log.w(TAG, "x: HTTP ${e.code}")
        throw when (e.code) {
            // Not worth retrying right away: the limit is per 15 minutes.
            401, 403, 429 -> UserException(R.string.err_rate_limited, platform.displayName)
            400, 404 -> UserException(R.string.err_extract_failed, platform.displayName)
            else -> e
        }
    } catch (e: JSONException) {
        Log.w(TAG, "x: no guest token", e)
        throw UserException(R.string.err_extract_failed, platform.displayName)
    }

    private fun encode(json: JSONObject): String = URLEncoder.encode(json.toString(), "UTF-8")

    /** The post in the API's answer, or the reason why there is none. */
    private fun readPost(response: JSONObject): JSONObject {
        val result = response.getJSONObject("data").optJSONObject("tweetResult")?.optJSONObject("result")
            ?: throw UserException(R.string.err_unavailable) // deleted or suspended
        when (result.optString("__typename")) {
            "TweetUnavailable" -> throw UserException(
                if (result.optString("reason").startsWith("Nsfw")) R.string.err_age_restricted else R.string.err_unavailable,
            )
            "TweetTombstone" -> throw UserException(
                if (result.optJSONObject("tombstone")?.optString("__typename") == "BlurredMediaTombstone") {
                    R.string.err_age_restricted
                } else {
                    R.string.err_unavailable
                },
            )
        }
        return unwrap(result).also { it.getJSONObject("legacy") }
    }

    /** Posts with limited visibility are wrapped in another object. */
    private fun unwrap(result: JSONObject): JSONObject = result.optJSONObject("tweet") ?: result

    /** The post's own media, or else the media of the post it quotes. */
    private fun readMedia(post: JSONObject): Extraction {
        val media = ownMedia(post).ifEmpty {
            post.optJSONObject("quoted_status_result")?.optJSONObject("result")?.let { ownMedia(unwrap(it)) }.orEmpty()
        }
        val available = media.filter {
            // Absent, or "Available"; otherwise for example geo-blocked.
            val status = it.optJSONObject("ext_media_availability")?.optString("status").orEmpty()
            status.isEmpty() || status.equals("Available", ignoreCase = true)
        }
        if (media.isNotEmpty() && available.isEmpty()) throw UserException(R.string.err_unavailable)
        val items = available.mapNotNull(::mediaItem)
        if (available.isNotEmpty() && items.isEmpty()) throw UserException(R.string.err_extract_failed, platform.displayName)
        return Extraction(platform, title = null, items = items, unavailable = media.size - items.size)
    }

    /** Media objects attached to [post] (for a repost: to the original), or shown in its card. */
    private fun ownMedia(post: JSONObject): List<JSONObject> {
        val legacy = post.optJSONObject("legacy")
        legacy?.optJSONObject("retweeted_status_result")?.optJSONObject("result")?.let { return ownMedia(unwrap(it)) }
        val attached = legacy?.optJSONObject("extended_entities")?.optJSONArray("media")
        if (attached != null && attached.length() > 0) {
            return (0 until attached.length()).mapNotNull { attached.optJSONObject(it) }
        }
        val card = post.optJSONObject("card")?.optJSONObject("legacy") ?: return emptyList()
        return when (card.optString("name").substringAfterLast(':')) {
            "broadcast" -> throw UserException(R.string.err_live)
            "unified_card" -> cardMedia(card)
            else -> emptyList()
        }
    }

    /**
     * A "unified card" is JSON inside a string. Only media its components show belongs to the post
     * (the rest are for example previews), unless the card shows its media in a way not known here.
     */
    private fun cardMedia(card: JSONObject): List<JSONObject> {
        val values = card.optJSONArray("binding_values") ?: return emptyList()
        val text = (0 until values.length()).mapNotNull { values.optJSONObject(it) }
            .firstOrNull { it.optString("key") == "unified_card" }
            ?.optJSONObject("value")?.optString("string_value")
            ?: return emptyList()
        val content = JSONObject(text)
        val entities = content.optJSONObject("media_entities") ?: return emptyList()
        val components = content.optJSONObject("component_objects") ?: return emptyList()
        return components.keys().asSequence().toList().sorted() // media_1, media_2, …
            .mapNotNull { components.optJSONObject(it) }
            .filter { it.optString("type") == "media" }
            .mapNotNull { component -> component.optJSONObject("data")?.optString("id")?.let(entities::optJSONObject) }
            .ifEmpty { entities.keys().asSequence().toList().sorted().mapNotNull(entities::optJSONObject) }
    }

    private fun mediaItem(media: JSONObject): MediaItem? {
        if (media.optString("type") == "photo") return photo(media.optString("media_url_https"))
        val variants = media.optJSONObject("video_info")?.optJSONArray("variants") ?: return null
        val best = (0 until variants.length()).mapNotNull { variants.optJSONObject(it) }
            .filter { it.optString("content_type") == "video/mp4" && it.optString("url").startsWith("http") }
            .maxByOrNull { it.optInt("bitrate", 0) }
            ?: return null
        return MediaItem(MediaType.VIDEO, MediaSource(best.getString("url")), extension = "mp4")
    }

    /** `…/media/KEY.jpg` is a reduced copy; `?format=jpg&name=orig` is the original upload. */
    private fun photo(url: String): MediaItem? {
        if (!url.startsWith("http")) return null
        val plain = url.substringBefore('?')
        val extension = plain.substringAfterLast('/').substringAfterLast('.', "jpg")
        val original = plain.removeSuffix(".$extension") + "?format=$extension&name=orig"
        return MediaItem(MediaType.IMAGE, MediaSource(original), extension = extension)
    }
}
