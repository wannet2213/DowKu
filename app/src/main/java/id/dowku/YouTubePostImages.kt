package id.dowku

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import java.net.URI

internal object YouTubePostImages {
    private val identifier = Regex("[A-Za-z0-9_-]{12,100}")
    private val videoIdentifier = Regex("[A-Za-z0-9_-]{11}")
    private const val ANDROID_CLIENT_VERSION = "21.47.484"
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

    fun isPhotoShort(url: String): Boolean {
        if (postId(url) == null) return false
        val uri = Uri.parse(url)
        return when (uri.pathSegments.firstOrNull()) {
            "shorts" -> true
            "post" -> uri.getQueryParameter("surface") == "shorts"
            else -> false
        }
    }

    fun hasAudio(result: MediaResult?): Boolean = audioItems(result).isNotEmpty()

    fun resolveAudioVideoId(url: String): String? {
        val share = httpLink(url)?.takeIf(::isPhotoShort) ?: return null
        // The mobile app resolves the share to a post player. The web client resolves it to the photo gallery.
        val client = JSONObject().put("clientName", "ANDROID").put("clientVersion", ANDROID_CLIENT_VERSION)
        val request = JSONObject().put("context", JSONObject().put("client", client)).put("url", share)
        val headers = mapOf("Content-Type" to "application/json", "X-YouTube-Client-Name" to "3",
            "X-YouTube-Client-Version" to ANDROID_CLIENT_VERSION)
        return HttpMedia.withConnection("https://www.youtube.com/youtubei/v1/navigation/resolve_url?prettyPrint=false",
            headers = headers, requestBody = request.toString().encodeToByteArray()) { connection ->
            val response = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            val reel = response.optJSONObject("endpoint")?.optJSONObject("reelWatchEndpoint")
            reel?.takeIf { it.optString("videoType") == "REEL_VIDEO_TYPE_POST" }
                ?.optString("videoId")?.takeIf(videoIdentifier::matches)
        }
    }

    fun withShortAudio(photos: MediaResult?, short: MediaResult): MediaResult {
        val audio = audioItems(short)
        if (photos == null) return short
        if (audio.isEmpty()) return photos
        return when (photos) {
            is MediaSource -> MediaCollection(photos.title, photos.host, listOf(item(photos)) + audio)
            is MediaCollection -> photos.copy(items = photos.items + audio)
        }
    }

    private fun audioItems(result: MediaResult?): List<MediaItem> = when (result) {
        is MediaSource -> listOf(item(result)).filter { result.choices.any { it.kind == MediaKind.AUDIO } }
        is MediaCollection -> result.items.filter { it.source?.choices?.any { choice -> choice.kind == MediaKind.AUDIO } == true }
        null -> emptyList()
    }

    private fun item(source: MediaSource) = MediaItem(source.title, MediaTarget(source.choices.first().url), source)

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
        } + listOfNotNull(readAudio(document, post, attachment, page)?.let(::item))
        return when (items.size) {
            0 -> null
            1 -> items.single().source
            else -> MediaCollection(title, host, items)
        }
    }

    private fun readAudio(doc: Document, post: JSONObject, attachment: JSONObject, page: String): MediaSource? {
        val nodes = listOfNotNull(post, attachment, attachment.optJSONObject("postMultiImageRenderer"))
        val tracks = nodes.flatMap { node ->
            listOf("audio", "audioTrack", "audioRenderer", "postAudio", "music").mapNotNull(node::optJSONObject)
        }
        val direct = tracks.flatMap { track ->
            listOf("url", "audioUrl", "contentUrl").mapNotNull {
                PostAudio.choice(track.optString(it), page, track.optString("mimeType"))
            }
        }
        val choices = direct.ifEmpty {
            PublicMedia.read(doc, page, "Audio postingan").files.flatMap { it.choices }.mapNotNull { choice ->
                if (choice.kind != MediaKind.AUDIO) null
                else PostAudio.choice(choice.url, page, mimeFor(choice.extension, MediaKind.AUDIO))
            }
        }
        return PostAudio.source("Audio postingan YouTube", page, choices)
            ?.let(AlternateMedia::withConversions)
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
