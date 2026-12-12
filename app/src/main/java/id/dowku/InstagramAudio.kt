package id.dowku

import org.json.JSONObject
import java.net.URI

internal object InstagramAudio {
    private val trackId = Regex("[0-9]{1,25}")
    private val identityKeys = listOf("audio_cluster_id", "audio_asset_id", "original_sound_audio_asset_id", "music_canonical_id")

    fun resolve(id: String, page: String): MediaSource? {
        if (!trackId.matches(id)) return null
        val form = "audio_cluster_id=$id&original_sound_audio_asset_id=$id&tab_type=clips"
        val headers = mapOf("Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "application/json", "X-IG-App-ID" to "936619743392459")
        return HttpMedia.withConnection("https://i.instagram.com/api/v1/clips/music/", referer = page,
            headers = headers, requestBody = form.encodeToByteArray()) { connection ->
            val response = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            if (response.optString("status") != "ok" || response.optBoolean("is_music_page_restricted")) return@withConnection null
            val metadata = response.optJSONObject("metadata") ?: return@withConnection null
            val music = metadata.optJSONObject("music_info")?.optJSONObject("music_asset_info")
            val original = metadata.optJSONObject("original_sound_info")
            val asset = listOfNotNull(music, original).firstOrNull { candidate ->
                identityKeys.any { candidate.optString(it) == id }
            } ?: return@withConnection null
            val name = asset.optString("title").ifBlank { asset.optString("original_audio_title") }.trim()
            val artist = asset.optString("display_artist").trim()
            val title = listOf(name, artist).filter(String::isNotBlank).joinToString(" - ").take(120)
            val address = httpLink(asset.optString("progressive_download_url")) ?: return@withConnection null
            val uri = URI(address)
            val host = uri.host.lowercase()
            if (uri.scheme != "https" || !(host.endsWith(".cdninstagram.com") || host.endsWith(".fbcdn.net"))) {
                return@withConnection null
            }
            PostAudio.source(title, page, listOfNotNull(PostAudio.choice(address, page, "audio/mp4")))
        }
    }

    fun idFrom(assets: List<JSONObject>): String? = assets.firstNotNullOfOrNull { asset ->
        identityKeys.firstNotNullOfOrNull { key -> asset.optString(key).takeIf(trackId::matches) }
    }
}
