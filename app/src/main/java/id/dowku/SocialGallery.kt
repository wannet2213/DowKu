package id.dowku

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import java.math.BigInteger
import java.net.URI

internal object SocialGallery {
    private val instagramCode = Regex("[A-Za-z0-9_-]{5,28}")
    private val instagramTrackId = Regex("[0-9]{1,25}")
    private val instagramHosts = setOf("instagram.com", "www.instagram.com", "m.instagram.com")
    private val tiktokId = Regex("[0-9]{10,25}")
    private val shortcodeAlphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val instagramState = Regex("""(?:_sharedData\s*=\s*|__additionalDataLoaded\s*\(\s*['"][^'"]*['"]\s*,\s*)(?=\{)""")
    private val threadsHosts = setOf("threads.com", "www.threads.com", "threads.net", "www.threads.net")
    private val threadsHandle = Regex("@[A-Za-z0-9._]+")
    private val imageWidth = Regex("""(\S+)\s+([1-9][0-9]*)w(?=\s*(?:,|$))""")
    private val platforms = setOf("instagram.com", "tiktok.com", "youtube.com", "youtu.be", "facebook.com", "fb.watch",
        "bilibili.com", "b23.tv", "x.com", "twitter.com", "threads.com", "threads.net")

    fun instagramId(page: String): String? {
        val uri = Uri.parse(page)
        if (uri.host?.lowercase() !in instagramHosts) return null
        val path = uri.pathSegments
        if (path.startsWithInstagramAudio()) return null
        val index = path.indexOfFirst { it in setOf("p", "reel", "reels", "tv") }
        return if (index !in 0..1) null else path.getOrNull(index + 1)?.takeIf(instagramCode::matches)
    }

    fun instagramAudioId(page: String): String? {
        val uri = Uri.parse(page)
        if (uri.host?.lowercase() !in instagramHosts) return null
        val path = uri.pathSegments
        return path.takeIf { it.size == 3 && it.startsWithInstagramAudio() }
            ?.get(2)?.takeIf(instagramTrackId::matches)
    }

    private fun List<String>.startsWithInstagramAudio() = getOrNull(0) == "reels" && getOrNull(1) == "audio"

    private fun tiktokPostId(page: String): String? {
        val uri = Uri.parse(page)
        if (uri.host?.lowercase() !in setOf("tiktok.com", "www.tiktok.com", "m.tiktok.com")) return null
        val path = uri.pathSegments
        return if (path.size == 3 && path[0].startsWith("@") && path[1] in setOf("photo", "video"))
            path[2].takeIf(tiktokId::matches) else null
    }

    fun threadsId(page: String): String? {
        val uri = Uri.parse(page)
        if (uri.host?.lowercase() !in threadsHosts) return null
        val path = uri.pathSegments
        val id = when {
            path.size == 2 && path[0] == "t" -> path[1]
            path.size in 3..4 && threadsHandle.matches(path[0]) && path[1] == "post" &&
                (path.size == 3 || path[3] == "embed") -> path[2]
            else -> null
        }
        return id?.takeIf(instagramCode::matches)
    }

    fun threadsEmbedUrl(page: String): String? {
        val id = threadsId(page) ?: return null
        val path = Uri.parse(page).pathSegments
        if (path.size != 3) return null
        return "https://www.threads.com/${path[0]}/post/$id/embed"
    }

    fun isSocialPost(page: String) = instagramId(page) != null || tiktokPostId(page) != null || threadsId(page) != null

    fun isPlatform(page: String): Boolean {
        val host = URI(page).host.lowercase()
        return platforms.any { host == it || host.endsWith(".$it") }
    }

    fun read(doc: Document, page: String): List<MediaSource> {
        val instagram = instagramId(page)
        if (instagram != null) return readMetaPost(doc, page, instagram, "Instagram").ifEmpty {
            if ("embed" in Uri.parse(page).pathSegments) readInstagramPhotoEmbed(doc, page, instagram) else emptyList()
        }
        val threads = threadsId(page)
        if (threads != null) return readMetaPost(doc, page, threads, "Threads").ifEmpty {
            if (Uri.parse(page).lastPathSegment == "embed") readThreadsEmbed(doc, page, threads) else emptyList()
        }
        val tiktok = tiktokPostId(page)
        return if (tiktok == null) emptyList() else readTikTok(doc, page, tiktok)
    }

    private fun states(doc: Document) = doc.select("script").asSequence().mapNotNull { script ->
        val text = script.data()
        val offset = if (script.attr("type") == "application/json" || script.hasAttr("data-sjs") ||
            script.id() in setOf("__UNIVERSAL_DATA_FOR_REHYDRATION__", "SIGI_STATE")) 0
            else instagramState.find(text)?.range?.last?.plus(1) ?: return@mapNotNull null
        runCatching { JSONTokener(text.substring(offset)).nextValue() }.getOrNull()
    }

    fun readWebState(page: String, title: String, scripts: JSONArray?, id: String, platform: String): List<MediaSource> {
        if (scripts == null) return emptyList()
        val states = (0 until scripts.length()).asSequence().mapNotNull { index ->
            runCatching { JSONTokener(scripts.getString(index)).nextValue() }.getOrNull()
        }
        return readMetaPost(states, page, id, platform, title)
    }

    private fun find(node: Any?, depth: Int = 0, predicate: (JSONObject) -> Boolean): JSONObject? {
        if (depth > 48 || Thread.currentThread().isInterrupted) return null
        return when (node) {
            is JSONObject -> if (predicate(node)) node
                else node.keys().asSequence().firstNotNullOfOrNull { find(node.opt(it), depth + 1, predicate) }
            is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { find(node.opt(it), depth + 1, predicate) }
            else -> null
        }
    }

    private fun readMetaPost(doc: Document, page: String, shortcode: String, platform: String): List<MediaSource> =
        readMetaPost(states(doc), page, shortcode, platform, doc.title().trim().take(46))

    private fun readMetaPost(
        states: Sequence<Any>, page: String, shortcode: String, platform: String, pageTitle: String
    ): List<MediaSource> {
        val mediaId = mediaId(shortcode)
        fun samePost(node: JSONObject): Boolean {
            val id = node.optString("pk").ifBlank { node.optString("id") }.substringBefore('_')
            return node.optString("shortcode") == shortcode || node.optString("code") == shortcode || id == mediaId
        }
        fun media(node: JSONObject): JSONObject {
            if (platform != "Threads" || instagramChildren(node).isNotEmpty()) return node
            val linked = node.optJSONObject("text_post_app_info")?.optJSONObject("linked_inline_media")
                ?: return node
            return if (instagramChildren(linked).isNotEmpty() ||
                (linked.optJSONObject("image_versions2")?.optJSONArray("candidates")?.length() ?: 0) > 0 ||
                (linked.optJSONArray("video_versions")?.length() ?: 0) > 0 ||
                listOf("display_url", "video_url").any { httpLink(linked.optString(it)) != null }
            ) linked else node
        }
        val post = states.mapNotNull { state ->
            find(state) { samePost(it) && instagramChildren(media(it)).isNotEmpty() }
                ?: find(state) { node ->
                    samePost(node) && listOf("image_versions2", "video_versions", "display_url", "video_url").any(media(node)::has)
                }
        }.map(::media).maxByOrNull { instagramChildren(it).size } ?: return emptyList()
        val album = instagramChildren(post)
        val expected = post.optInt("carousel_media_count")
        if (expected > 1 && album.size < expected || album.isEmpty() &&
            (post.optInt("media_type") == 8 || post.optString("__typename").endsWith("Sidecar"))) return emptyList()
        val children = album.ifEmpty { listOf(post) }
        val title = pageTitle.ifBlank { "$platform $shortcode" }
        val sources = children.mapIndexedNotNull { index, child ->
            val video = child.optInt("media_type") == 2 || child.optBoolean("is_video") ||
                child.optString("__typename").endsWith("Video") ||
                (child.optJSONArray("video_versions")?.length() ?: 0) > 0 ||
                httpLink(child.optString("video_url")) != null
            val kind = if (video) MediaKind.VIDEO else MediaKind.IMAGE
            val shape = child.optJSONObject("dimensions")
            val width = child.optInt("original_width", shape?.optInt("width") ?: 0)
            val height = child.optInt("original_height", shape?.optInt("height") ?: 0)
            val variants = if (video) {
                variants(child.optJSONArray("video_versions")) + Asset(child.optString("video_url"), width, height)
            } else {
                variants(child.optJSONObject("image_versions2")?.optJSONArray("candidates")) +
                    variants(child.optJSONArray("display_resources")) + Asset(child.optString("display_url"), width, height)
            }
            val choices = if (kind == MediaKind.IMAGE && platform == "Instagram") {
                val original = InstagramPhoto.Size.from(child.optInt("original_width"), child.optInt("original_height"))
                instagramPhotoChoices(variants, page, original, InstagramPhoto.Size.from(width, height))
            } else variants.distinctBy { it.url }.filter { asset ->
                width <= 0 || height <= 0 || asset.width <= 0 || asset.height <= 0 ||
                    kotlin.math.abs(asset.width.toDouble() * height / (asset.height.toDouble() * width) - 1) < .035
            }.sortedByDescending { it.width.toLong() * it.height }
                .mapNotNull { asset -> asset.choice(kind, page) }
            if (choices.isEmpty()) null else MediaSource(if (children.size == 1) title else "${index + 1} - $title",
                hostOf(page), choices)
        }
        if (sources.size != children.size) return emptyList()
        return if (platform == "Instagram" && sources.any { it.choices.first().kind == MediaKind.IMAGE }) {
            sources + listOfNotNull(instagramAudio(post, page))
        } else sources
    }

    private fun instagramAudio(post: JSONObject, page: String): MediaSource? {
        val music = post.optJSONObject("music_metadata")?.optJSONObject("music_info")
        val clips = post.optJSONObject("clips_metadata")
        val clipMusic = clips?.optJSONObject("music_info")
        val assets = listOfNotNull(music?.optJSONObject("music_asset_info"), clipMusic?.optJSONObject("music_asset_info"),
            clipMusic?.optJSONObject("music_asset"), clips?.optJSONObject("original_sound_info"))
        for (asset in assets) {
            val choice = PostAudio.choice(asset.optString("progressive_download_url"), page, "audio/mp4") ?: continue
            val title = asset.optString("title").ifBlank { asset.optString("original_audio_title") }.take(75)
            return PostAudio.source(title, page, listOf(choice))
        }
        val id = InstagramAudio.idFrom(assets) ?: return null
        return AlternateMedia.attempt({
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
        }) { InstagramAudio.resolve(id, page) }
    }

    private fun mediaId(shortcode: String): String = shortcode.fold(BigInteger.ZERO) { value, character ->
        value.shiftLeft(6).add(BigInteger.valueOf(shortcodeAlphabet.indexOf(character).toLong()))
    }.toString()

    private fun readInstagramPhotoEmbed(doc: Document, page: String, code: String): List<MediaSource> {
        val expectedId = mediaId(code)
        val post = doc.select(".Embed[data-media-type=GraphImage][data-media-id]").singleOrNull {
            it.attr("data-media-id") == expectedId && instagramId(it.attr("data-permalink")) == code
        } ?: return emptyList()
        val image = post.select(".EmbeddedMedia img.EmbeddedMediaImage").singleOrNull() ?: return emptyList()
        val variants = imageCandidates(image.attr("srcset"), page) + Asset(image.absUrl("src"), 0, 0)
        val choices = instagramPhotoChoices(variants, page)
        return if (choices.isEmpty()) emptyList() else listOf(MediaSource("Instagram $code", hostOf(page), choices))
    }

    private fun imageCandidates(srcset: String, page: String): List<Asset> =
        imageWidth.findAll(srcset).mapNotNull { match ->
            val width = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val address = runCatching { URI(page).resolve(match.groupValues[1].trimStart(',')).toString() }.getOrNull()
                ?: return@mapNotNull null
            Asset(address, width, 0)
        }.sortedByDescending { it.width }.toList()

    private fun readThreadsEmbed(doc: Document, page: String, id: String): List<MediaSource> {
        val link = doc.selectFirst(".Embed .LinkContainer a[href]")?.absUrl("href") ?: return emptyList()
        if (threadsId(link) != id) return emptyList()
        val post = doc.select(".EmbedContainer .OuterContainerFull").singleOrNull() ?: return emptyList()
        val title = post.selectFirst(".BodyTextContainer")?.text()?.take(42).orEmpty().ifBlank { "Threads $id" }
        val attachmentClasses = ".SingleInnerMediaContainer, .MediaScrollImageContainer"
        val quotes = ".SingleInnerMediaContainerQuote, .SoloMediaContainerQuotePost, .MediaScrollContainerQuote"
        val sources = post.select("video, audio, img").mapNotNull { element ->
            val slide = element.closest(attachmentClasses) ?: return@mapNotNull null
            if (element.closest(quotes) != null || element.closest(".OuterContainer") != post) return@mapNotNull null
            val kind = when (element.normalName()) {
                "video" -> MediaKind.VIDEO
                "audio" -> MediaKind.AUDIO
                else -> MediaKind.IMAGE
            }
            val candidates = if (kind == MediaKind.IMAGE) {
                if (slide.selectFirst("video") != null) return@mapNotNull null
                imageCandidates(element.attr("srcset"), page) + Asset(element.absUrl("src"), 0, 0)
            } else {
                (listOf(element) + element.select("source")).map { Asset(it.absUrl("src"), 0, 0) }
            }
            candidates.mapNotNull { it.choice(kind, link) }.distinctBy { it.url }.takeIf { it.isNotEmpty() }
        }.distinctBy { it.first().url }
        return sources.mapIndexed { index, choices ->
            MediaSource(if (sources.size == 1) title else "${index + 1} - $title", hostOf(page), choices)
        }
    }

    private fun instagramChildren(node: JSONObject): List<JSONObject> =
        node.optJSONArray("carousel_media")?.objects()
            ?: node.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")?.objects()
                ?.mapNotNull { it.optJSONObject("node") }.orEmpty()

    private fun readTikTok(doc: Document, page: String, id: String): List<MediaSource> {
        val post = states(doc).mapNotNull { state ->
            find(state) { it.optString("id") == id && it.has("imagePost") }
        }.maxByOrNull { it.optJSONObject("imagePost")?.optJSONArray("images")?.length() ?: 0 } ?: return emptyList()
        val images = post.optJSONObject("imagePost")?.optJSONArray("images")?.objects().orEmpty()
        val title = post.optString("desc").trim().take(46).ifBlank { "TikTok $id" }
        val sources = images.mapIndexedNotNull { index, image ->
            val urls = image.optJSONObject("imageURL")?.optJSONArray("urlList").httpLinks()
            val choice = Asset(urls.firstOrNull().orEmpty(), image.optInt("imageWidth"), image.optInt("imageHeight"))
                .choice(MediaKind.IMAGE, page)?.copy(urlAlternates = urls.drop(1)) ?: return@mapIndexedNotNull null
            MediaSource(if (images.size == 1) title else "${index + 1} - $title", hostOf(page), listOf(choice))
        }
        if (sources.isEmpty()) return sources
        val music = post.optJSONObject("music") ?: return sources
        val audio = PostAudio.choice(music.optString("playUrl"), page, "audio/mpeg")
        return sources + listOfNotNull(PostAudio.source(music.optString("title").take(75), page, listOfNotNull(audio)))
    }

    private fun variants(array: JSONArray?) = array?.objects().orEmpty().map {
        Asset(it.optString("url").ifBlank { it.optString("src") },
            it.optInt("width", it.optInt("config_width")), it.optInt("height", it.optInt("config_height")))
    }

    fun instagramPhotos(item: JSONObject, page: String): List<MediaChoice> {
        // The Instagram extractor puts photos in this array even for an image-only carousel item.
        if (item.optJSONArray("formats")?.length() != 0 || item.optDouble("duration", 0.0) > 0 ||
            item.optBoolean("has_drm") || item.optString("has_drm") == "maybe") return emptyList()
        val original = InstagramPhoto.Size.from(item.optInt("original_width"), item.optInt("original_height"))
        return instagramPhotoChoices(variants(item.optJSONArray("thumbnails")), page, original)
    }

    private fun instagramPhotoChoices(
        assets: List<Asset>, page: String, declared: InstagramPhoto.Size? = null, legacy: InstagramPhoto.Size? = null
    ): List<MediaChoice> {
        val variants = assets.filter { httpLink(it.url) != null }.distinctBy { it.url }
            .map { it to InstagramPhoto.rendition(it.url) }
        val inferred = variants.asSequence().filter { (asset, info) -> info.crop == null && asset.width != asset.height }
            .mapNotNull { (asset, _) -> InstagramPhoto.Size.from(asset.width, asset.height) }
            .maxByOrNull { it.area }
        val source = declared ?: variants.mapNotNull { it.second.source }.maxByOrNull { it.area }
            ?: legacy?.takeIf { it.width != it.height || inferred == null } ?: inferred
        val choices = variants.filter { (asset, info) ->
            if (info.crop?.changesFrame(source) == true) return@filter false
            val actual = InstagramPhoto.Size.from(asset.width, asset.height)
            source == null || actual == null || actual.matches(source)
        }.sortedWith(compareByDescending<Pair<Asset, InstagramPhoto.Rendition>> { (asset, info) ->
            if (info.resize == null && asset.width == 0) source?.area ?: Long.MAX_VALUE
            else asset.width.toLong() * (asset.height.takeIf { it > 0 } ?: asset.width)
        }.thenBy { it.second.resize != null }).mapNotNull { (asset, _) ->
            asset.choice(MediaKind.IMAGE, page)?.copy(
                label = if (asset.width > 0 && asset.height > 0) "${asset.width} × ${asset.height}"
                    else if (asset.width > 0) "Hingga ${asset.width} px" else "Ukuran sumber",
                imageSourceWidth = source?.width ?: 0, imageSourceHeight = source?.height ?: 0
            )
        }
        val best = choices.firstOrNull() ?: return emptyList()
        val mirrors = if (source == null) emptyList() else choices.drop(1).take(8).map { it.url }
        return listOf(best.copy(label = "Ukuran sumber", detail = details(best.label.takeUnless { it == "Ukuran sumber" }.orEmpty(),
            best.detail), urlAlternates = mirrors)) + choices.drop(1)
    }

    private fun JSONArray.objects() = (0 until minOf(length(), 100)).mapNotNull(::optJSONObject)

    private data class Asset(val url: String, val width: Int, val height: Int) {
        fun choice(kind: MediaKind, page: String): MediaChoice? {
            val link = httpLink(url) ?: return null
            val ext = mediaFile("", URI(link).path)?.takeIf { it.kind == kind }?.extension.orEmpty()
            val label = when {
                kind == MediaKind.VIDEO && height > 0 -> "${height}p"
                kind == MediaKind.IMAGE && width > 0 && height > 0 -> "$width × $height"
                else -> "Ukuran sumber"
            }
            return MediaChoice(kind, label, ext.takeIf(String::isNotEmpty)?.formatLabel() ?: "Format sumber",
                link, ext, referer = page)
        }
    }
}
