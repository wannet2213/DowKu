package id.dowku

import android.net.Uri
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import java.net.URI

internal object FacebookPost {
    private val hosts = setOf("facebook.com", "www.facebook.com", "web.facebook.com", "m.facebook.com")
    private val identifier = Regex("[A-Za-z0-9_-]{1,120}")
    val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.5",
        "Sec-Fetch-Mode" to "navigate"
    )

    fun sharedPost(url: String): Boolean {
        val uri = Uri.parse(url)
        val path = uri.pathSegments
        return uri.host?.lowercase() in hosts && path.size == 3 &&
            path[0] == "share" && path[1] == "p" && identifier.matches(path[2])
    }

    fun permalink(url: String): String? {
        val uri = Uri.parse(url)
        if (uri.host?.lowercase() !in hosts) return null
        val path = uri.pathSegments
        val keys = when {
            path.singleOrNull() in setOf("story.php", "permalink.php") &&
                uri.getQueryParameter("story_fbid")?.let(identifier::matches) == true -> listOf("story_fbid", "id")
            path.singleOrNull() in setOf("photo", "photo.php") &&
                uri.getQueryParameter("fbid")?.let(identifier::matches) == true -> listOf("fbid")
            ("posts" in path || "permalink" in path) &&
                path.lastOrNull()?.let(identifier::matches) == true -> emptyList()
            else -> return null
        }
        return uri.buildUpon().scheme("https").authority("web.facebook.com").clearQuery().fragment(null).apply {
            for (key in keys) uri.getQueryParameter(key)?.takeIf(identifier::matches)?.let { appendQueryParameter(key, it) }
        }.build().toString()
    }

    fun desktopShareUrl(url: String): String =
        Uri.parse(url).buildUpon().scheme("https").authority("web.facebook.com").fragment(null).build().toString()

    fun embedUrl(permalink: String): String = Uri.parse("https://web.facebook.com/plugins/post.php").buildUpon()
        .appendQueryParameter("href", permalink).build().toString()

    fun readEmbed(doc: Document, responseUrl: String, postUrl: String): List<MediaSource> {
        val embed = Uri.parse(responseUrl)
        if (embed.host?.lowercase() !in hosts || embed.path != "/plugins/post.php" ||
            embed.getQueryParameter("href")?.let(::permalink) != postUrl) return emptyList()

        val heading = doc.selectFirst(".userContent")?.text().orEmpty().trim().take(65)
        val title = heading.ifBlank { "Postingan Facebook" }
        val files = linkedMapOf<Pair<MediaKind, String>, MediaChoice>()
        for (script in doc.select("script[type=application/ld+json]").take(50)) {
            val post = runCatching { JSONTokener(script.data()).nextValue() as? JSONObject }.getOrNull() ?: continue
            if (post.optString("@type") != "SocialMediaPosting" || permalink(post.optString("url")) == null) continue
            for ((key, kind) in listOf("image" to MediaKind.IMAGE, "video" to MediaKind.VIDEO, "audio" to MediaKind.AUDIO)) {
                val array = post.optJSONArray(key)
                val items = if (array == null) listOfNotNull(post.optJSONObject(key))
                    else (0 until minOf(array.length(), 60)).mapNotNull(array::optJSONObject)
                for (item in items) {
                    val url = httpLink(item.optString("contentUrl")) ?: continue
                    val uri = URI(url)
                    if (uri.scheme != "https" || !uri.host.lowercase().endsWith(".fbcdn.net")) continue
                    val file = mediaFile(item.optString("encodingFormat"), uri.path)?.takeIf { it.kind == kind } ?: continue
                    val width = item.optInt("width")
                    val height = item.optInt("height")
                    val label = when {
                        kind == MediaKind.IMAGE && width > 0 && height > 0 -> "$width × $height"
                        kind == MediaKind.VIDEO && height > 0 -> "${height}p"
                        else -> "File asli"
                    }
                    files.putIfAbsent(kind to uri.path,
                        MediaChoice(kind, label, file.extension.formatLabel(), url, file.extension, referer = postUrl))
                }
            }
        }
        return files.values.mapIndexed { index, choice ->
            val name = if (files.size == 1) title else "${choice.kind.label} ${index + 1} - $title"
            MediaSource(name, hostOf(postUrl), listOf(choice))
        }
    }
}
