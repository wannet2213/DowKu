package id.dowku

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import java.net.URI

internal object YouTubePostImages {
    private val identifier = Regex("[A-Za-z0-9_-]{12,100}")
    private val initialData = Regex("""(?:ytInitialData|window\[['"]ytInitialData['"]\])\s*=\s*(?=[{'"])""")
    private val escapedCharacter = Regex("""\\(?:x([0-9a-fA-F]{2})|.)""")
    private val resizeParameter = Regex("[swh][0-9]{1,6}")
    private val photoHosts = setOf("yt3.ggpht.com", "yt3.googleusercontent.com")

    fun postId(url: String): String? {
        val uri = Uri.parse(url)
        if (uri.host?.lowercase() !in setOf("youtube.com", "www.youtube.com", "m.youtube.com")) return null
        val segments = uri.pathSegments
        val id = when {
            segments.size == 2 && segments[0] == "post" -> segments[1]
            segments.size == 2 && segments[0] == "shorts" && segments[1].startsWith("Ug") -> segments[1]
            segments.lastOrNull() in setOf("community", "posts") -> uri.getQueryParameter("lb")
            else -> null
        }
        return id?.takeIf(identifier::matches)
    }

    fun read(document: Document, page: String, postId: String): MediaResult? {
        val post = document.select("script").asSequence().mapNotNull { script ->
            val text = script.data()
            val assignment = initialData.find(text) ?: return@mapNotNull null
            val data = runCatching {
                val value = text.substring(assignment.range.last + 1)
                val parsed = if (value.startsWith("{")) JSONTokener(value).nextValue()
                else {
                    // The mobile page wraps the JSON in a JavaScript string with \xNN escapes.
                    val quoted = escapedCharacter.replace(value) { match ->
                        val hex = match.groupValues[1]
                        if (hex.isEmpty()) match.value else "\\u00$hex"
                    }
                    val decoded = JSONTokener(quoted).nextValue() as? String ?: return@runCatching null
                    JSONTokener(decoded).nextValue()
                }
                parsed as? JSONObject
            }.getOrNull()
            findPost(data?.optJSONObject("contents"), postId, 0)
        }.firstOrNull() ?: return null
        val attachment = post.optJSONObject("backstageAttachment") ?: return null
        val gallery = attachment.optJSONObject("postMultiImageRenderer")?.optJSONArray("images")
        val groups = if (gallery == null) listOf(attachment)
            else (0 until gallery.length()).mapNotNull(gallery::optJSONObject)
        val caption = post.optJSONObject("contentText")?.optJSONArray("runs")
        val title = (0 until (caption?.length() ?: 0)).joinToString("") {
            caption?.optJSONObject(it)?.optString("text").orEmpty()
        }.replace(Regex("\\s+"), " ").trim().take(100)
            .ifBlank { document.title().trim().ifBlank { "Postingan YouTube" } }
        val host = hostOf(page)
        val items = groups.mapIndexedNotNull { index, group ->
            val thumbnails = group.optJSONObject("backstageImageRenderer")
                ?.optJSONObject("image")?.optJSONArray("thumbnails") ?: return@mapIndexedNotNull null
            val choices = choices(thumbnails, page)
            if (choices.isEmpty()) return@mapIndexedNotNull null
            val name = "Gambar ${index + 1} - ${title.take(42)}"
            MediaItem(name, MediaTarget(choices.first().url), MediaSource(name, host, choices))
        }
        return when (items.size) {
            0 -> null
            1 -> items.single().source
            else -> MediaCollection(title, host, items)
        }
    }

    private fun choices(thumbnails: JSONArray, page: String): List<MediaChoice> {
        val photos = (0 until thumbnails.length()).mapNotNull { index ->
            val image = thumbnails.optJSONObject(index) ?: return@mapNotNull null
            val url = httpLink(image.optString("url")) ?: return@mapNotNull null
            val width = image.optInt("width").coerceAtLeast(0)
            val height = image.optInt("height").coerceAtLeast(0)
            val size = if (width > 0 && height > 0) "$width × $height" else "Format sumber"
            val file = mediaFile("", URI(url).path)?.takeIf { it.kind == MediaKind.IMAGE }
            val choice = MediaChoice(MediaKind.IMAGE, size, file?.extension?.formatLabel() ?: "Format sumber",
                url, file?.extension.orEmpty(), referer = page)
            Photo(choice, width, height)
        }.sortedByDescending { it.width.toLong() * it.height }
        val original = photos.firstNotNullOfOrNull { photo ->
            val full = uncroppedUrl(photo.choice.url, 0) ?: return@firstNotNullOfOrNull null
            val resized = photo.longEdge.takeIf { it > 0 }?.let { uncroppedUrl(photo.choice.url, it) }
            photo.choice.copy(label = "Ukuran sumber", detail = "Rasio asli", url = full,
                urlAlternates = listOfNotNull(resized))
        }
        val sizes = photos.mapNotNull { photo ->
            val uncropped = uncroppedUrl(photo.choice.url, photo.longEdge) ?: return@mapNotNull photo.choice
            if (photo.longEdge == 0) return@mapNotNull null
            photo.choice.copy(label = "Hingga ${photo.longEdge} px", detail = "Rasio asli", url = uncropped)
        }
        return (listOfNotNull(original) + sizes).distinctBy { it.url }
    }

    private fun uncroppedUrl(url: String, size: Int): String? {
        val uri = URI(url)
        if (uri.scheme != "https" || uri.host.lowercase() !in photoHosts) return null
        val path = uri.rawPath
        val suffix = path.indexOf('=', path.lastIndexOf('/') + 1)
        if (suffix < 0 || !resizeParameter.matches(path.substring(suffix + 1).substringBefore('-'))) return null
        // The suffix contains the feed's crop and resize instructions. s0 requests the full image.
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "https://${uri.rawAuthority}${path.substring(0, suffix)}=s$size$query"
    }

    private data class Photo(val choice: MediaChoice, val width: Int, val height: Int) {
        val longEdge get() = maxOf(width, height)
    }

    private fun findPost(value: Any?, id: String, depth: Int): JSONObject? {
        if (depth > 50) return null
        return when (value) {
            is JSONObject -> {
                val post = value.optJSONObject("backstagePostRenderer")
                if (post?.optString("postId") == id) post
                else value.keys().asSequence().firstNotNullOfOrNull { findPost(value.opt(it), id, depth + 1) }
            }
            is JSONArray -> (0 until value.length()).firstNotNullOfOrNull { findPost(value.opt(it), id, depth + 1) }
            else -> null
        }
    }
}
