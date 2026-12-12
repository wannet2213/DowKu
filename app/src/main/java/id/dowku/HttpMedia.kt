package id.dowku

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

data class HttpInspection(
    val title: String,
    val url: String,
    val direct: MediaFile? = null,
    val size: Long = -1,
    val images: List<MediaSource> = emptyList(),
    val inlineImageCount: Int = 0,
    val embedded: List<MediaSource> = emptyList(),
    val postGallery: MediaResult? = null,
    val published: List<MediaSource> = emptyList()
)

object HttpMedia {
    private const val WINDOW = 1024 * 1024
    private const val POST_WINDOW = 4 * WINDOW
    private val dispositionName = Regex("""(?:^|;)\s*filename\s*=\s*(?:"([^"]*)"|([^;]*))""", RegexOption.IGNORE_CASE)
    private val encodedDispositionName = Regex("""(?:^|;)\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)""", RegexOption.IGNORE_CASE)

    fun inspect(url: String, resolvePhotoShortAudio: () -> MediaSource? = { null }): HttpInspection {
        val instagramAudio = SocialGallery.instagramAudioId(url)
        if (instagramAudio != null) {
            val track = AlternateMedia.attempt(::checkInterrupted) { InstagramAudio.resolve(instagramAudio, url) }
            if (track != null) return HttpInspection(track.title, url, published = listOf(track))
        }
        val facebook = FacebookPost.permalink(url)
        if (facebook != null || FacebookPost.sharedPost(url)) return inspectFacebook(url, facebook)
        val postId = YouTubePostImages.postId(url)
        val page = postId?.let { "https://www.youtube.com/post/$it" } ?: url
        if (postId == null || !YouTubePostImages.isPhotoShort(url)) {
            return withConnection(page) { inspectPage(it, postId) }
        }
        val attempt = runCatching { withConnection(page) { inspectPage(it, postId) } }
        if (attempt.exceptionOrNull() is InterruptedException) throw InterruptedException()
        val primary = attempt.getOrNull()
        val photos = primary?.postGallery
        if (primary != null && photos != null) {
            if (YouTubePostImages.hasAudio(photos)) return primary
            resolvePhotoShortAudio()?.let { audio ->
                return primary.copy(postGallery = YouTubePostImages.withShortAudio(photos, audio))
            }
        }
        val short = AlternateMedia.attempt(::checkInterrupted) { withConnection(url) { inspectPage(it, postId) } }
        val reel = short?.postGallery ?: return attempt.getOrThrow()
        val gallery = if (photos != null) YouTubePostImages.withShortAudio(photos, reel)
        else if (YouTubePostImages.hasAudio(reel)) reel
        else resolvePhotoShortAudio()?.let { YouTubePostImages.withShortAudio(reel, it) } ?: reel
        return (primary ?: short).copy(postGallery = gallery)
    }

    private fun inspectFacebook(url: String, permalink: String?): HttpInspection {
        val post = permalink ?: withConnection(FacebookPost.desktopShareUrl(url), headers = FacebookPost.headers) {
            FacebookPost.permalink(it.url.toString())
                ?: throw MediaException("Facebook belum membuka tautan ini untuk akses publik. Coba tautan postingan langsung.")
        }
        val embedded = AlternateMedia.attempt(::checkInterrupted) {
            withConnection(FacebookPost.embedUrl(post), headers = FacebookPost.headers) {
                inspectPage(it, facebookPost = post)
            }
        }
        if (embedded != null && embedded.published.isNotEmpty()) return embedded
        return AlternateMedia.attempt(::checkInterrupted) {
            withConnection(post, headers = FacebookPost.headers) { inspectPage(it) }.copy(url = post)
        } ?: HttpInspection("Postingan Facebook", post)
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    private fun inspectPage(
        connection: HttpURLConnection, requestedPostId: String? = null, facebookPost: String? = null
    ): HttpInspection {
        val finalUrl = connection.url.toString()
        val name = filename(connection)
        val type = connection.contentType.orEmpty()
        val file = mediaFile(type, name)
        if (file != null) {
            return HttpInspection(name.substringBeforeLast('.'), finalUrl, file, connection.contentLengthLong)
        }
        if (type.substringBefore(';').trim().lowercase(Locale.ROOT) !in setOf("", "text/html", "application/xhtml+xml")) {
            return HttpInspection(hostOf(finalUrl), finalUrl)
        }
        val postId = YouTubePostImages.postId(finalUrl) ?: requestedPostId
        val window = if (postId == null && !SocialGallery.isSocialPost(finalUrl)) WINDOW else POST_WINDOW
        val html = connection.inputStream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (output.size() < window) {
                val read = input.read(buffer, 0, minOf(buffer.size, window - output.size()))
                if (read == -1) break
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
        val charset = Regex("""charset\s*=\s*["']?([^;"'\s]+)""", RegexOption.IGNORE_CASE)
            .find(type)?.groupValues?.get(1)?.takeIf { runCatching { java.nio.charset.Charset.isSupported(it) }.getOrDefault(false) }
        val doc = html.inputStream().use { Jsoup.parse(it, charset, finalUrl) }
        val host = hostOf(finalUrl)
        val title = doc.title().trim().ifEmpty { host }
        if (facebookPost != null) {
            val attached = FacebookPost.readEmbed(doc, finalUrl, facebookPost)
            val postTitle = doc.selectFirst(".userContent")?.text().orEmpty().trim().take(65)
            return HttpInspection(postTitle.ifBlank { "Postingan Facebook" }, facebookPost, published = attached)
        }
        if (postId != null) {
            YouTubePostImages.read(doc, finalUrl, postId)?.let {
                return HttpInspection(title, finalUrl, postGallery = it)
            }
        }
        SocialGallery.instagramAudioId(finalUrl)?.let { return inspectInstagramAudio(doc, finalUrl, it) }
        val social = SocialGallery.read(doc, finalUrl)
        if (social.isNotEmpty()) return HttpInspection(title, finalUrl, published = social)
        val pageMedia = PublicMedia.read(doc, finalUrl, title)
        if (SocialGallery.isPlatform(finalUrl) || postId != null) {
            return HttpInspection(title, finalUrl, published = pageMedia.catalog)
        }
        val groups = mutableListOf<MediaSource>()
        val seen = mutableSetOf<String>()

        fun choice(address: String, title: String, size: String): MediaChoice? {
            val imageUrl = httpLink(address) ?: return null
            val extension = fileExtension(URI(imageUrl).path)
            val format = extension.takeIf { mimeFor(it, MediaKind.IMAGE).startsWith("image/") }.orEmpty()
            val detail = details(if (format.isBlank()) "Format sumber" else format.formatLabel(), size)
            return MediaChoice(MediaKind.IMAGE, title, detail, imageUrl, format, referer = finalUrl)
        }

        fun addGroup(title: String, variants: List<MediaChoice>) {
            val choices = variants.distinctBy { it.url }.filterNot { it.url in seen }
            if (choices.isEmpty()) return
            seen.addAll(choices.map { it.url })
            groups += MediaSource(title, host, choices)
        }

        for (image in doc.select("main img, article img, img")) {
            val width = image.attr("width")
            val height = image.attr("height")
            if (width.toIntOrNull() in 1..48 || height.toIntOrNull() in 1..48) continue
            val title = image.attr("alt").trim().take(90).ifBlank { "Gambar ${groups.size + 1}" }
            val sizes = mutableListOf(image)
            image.parent()?.takeIf { it.normalName() == "picture" }?.select("source")?.let(sizes::addAll)
            val variants = mutableListOf<MediaChoice>()
            val original = image.closest("a[href]")?.absUrl("href")?.takeIf { url ->
                httpLink(url) != null && mediaFile("", URI(url).path)?.kind == MediaKind.IMAGE
            } ?: image.absUrl("data-original").takeIf { httpLink(it) != null }
            original?.let { choice(it, "File asli", "") }?.let(variants::add)
            variants += sizes.flatMap(::srcset).sortedByDescending { it.width }
                .mapNotNull { choice(it.url, title, it.label) }
            val source = listOf("data-src", "src").firstNotNullOfOrNull { key ->
                image.absUrl(key).takeIf { httpLink(it) != null }
            }
            source?.let { choice(it, title, dimensions(width, height)) }?.let(variants::add)
            addGroup(title, variants)
        }
        return HttpInspection(title, finalUrl, images = groups, inlineImageCount = groups.size,
            embedded = pageMedia.files, published = pageMedia.catalog)
    }

    private data class ImageVariant(val url: String, val label: String, val width: Int)

    private fun srcset(element: Element): List<ImageVariant> {
        val base = runCatching { URI(element.baseUri()) }.getOrNull() ?: return emptyList()
        val value = element.attr("data-srcset").ifBlank { element.attr("srcset") }
        if (value.contains("data:", ignoreCase = true)) return emptyList()
        return value.split(',').mapNotNull {
            val parts = it.trim().split(Regex("\\s+"), limit = 2)
            val url = runCatching { base.resolve(parts[0]).toString() }.getOrNull() ?: return@mapNotNull null
            if (parts[0].isBlank() || httpLink(url) == null) return@mapNotNull null
            val density = parts.getOrNull(1).orEmpty()
            val width = density.removeSuffix("w").toIntOrNull()?.takeIf { density.endsWith("w") && it > 0 }
            val label = if (width != null) "$width px" else density.takeIf { it.matches(Regex("[0-9.]+x")) }.orEmpty()
            ImageVariant(url, label, width ?: 0)
        }
    }

    private fun inspectInstagramAudio(doc: Document, page: String, id: String): HttpInspection {
        val canonical = doc.selectFirst("meta[property=og:url]")?.absUrl("content").orEmpty()
        if (SocialGallery.instagramAudioId(canonical) != id) return HttpInspection("", page)
        val title = doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
            .trim().removeSuffix(" on Instagram").take(120)
        val mime = doc.selectFirst("meta[property=og:audio:type]")?.attr("content").orEmpty()
        val choices = doc.select("meta[property=og:audio], meta[property=og:audio:url], meta[property=og:audio:secure_url]")
            .mapNotNull { PostAudio.choice(it.absUrl("content"), page, mime) }
        val source = PostAudio.source(title.ifBlank { "Audio Instagram" }, page, choices)
        return HttpInspection(title, page, published = listOfNotNull(source))
    }

    private fun dimensions(width: String, height: String): String =
        if (width.toIntOrNull() != null && height.toIntOrNull() != null) "$width × $height" else ""

    fun filename(connection: HttpURLConnection): String {
        val disposition = connection.getHeaderField("Content-Disposition").orEmpty()
        val utf8 = encodedDispositionName.find(disposition)?.groupValues?.get(1)?.trim()?.let {
            runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrNull()
        }
        val regular = dispositionName.find(disposition)?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank)
        return utf8 ?: regular?.trim() ?: connection.url.path.substringAfterLast('/').let {
            runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it)
        }
    }

    internal inline fun <T> withConnection(
        url: String,
        referer: String = "",
        headers: Map<String, String> = emptyMap(),
        requestBody: ByteArray? = null,
        read: (HttpURLConnection) -> T
    ): T {
        var address = httpLink(url) ?: throw MediaException("Tautan HTTP atau HTTPS tidak valid.")
        repeat(9) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val connection = URI(address).toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Dowku/0.1")
                if (referer.isNotBlank()) {
                    val origin = URI(referer)
                    if (origin.scheme == "http" || connection.url.protocol == "https") {
                        connection.setRequestProperty("Referer", URI(origin.scheme, origin.authority, "/", null, null).toString())
                    }
                }

                headers.forEach(connection::setRequestProperty)
                if (requestBody != null) {
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(requestBody.size)
                    connection.outputStream.use { it.write(requestBody) }
                }
                val status = connection.responseCode
                if ("Range" in headers && status in setOf(400, 403, 405, 412, 416, 501)) {
                    throw HttpRangeRejected()
                }
                when (status) {
                    in 200..299 -> return read(connection)
                    301, 302, 303, 307, 308 -> {
                        if (requestBody != null) throw MediaException("Server mengalihkan permintaan data media.")
                        val location = connection.getHeaderField("Location")
                            ?: throw MediaException("Pengalihan tautan tidak valid.")
                        address = runCatching { httpLink(URI(address).resolve(location).toString()) }.getOrNull()
                            ?: throw MediaException("Pengalihan tautan tidak valid.")
                    }
                    401, 403 -> throw MediaException("Server membatasi akses ke tautan ini.")
                    404, 410 -> throw MediaException("Tautan sudah kedaluwarsa atau file tidak ditemukan.")
                    429 -> throw MediaException("Server membatasi permintaan. Coba lagi beberapa saat.")
                    else -> throw MediaException("Server gagal merespons (HTTP $status).")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw MediaException("Tautan memiliki terlalu banyak pengalihan.")
    }
}
