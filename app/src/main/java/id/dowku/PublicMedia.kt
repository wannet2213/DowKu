package id.dowku

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import java.net.URI

/** Direct media files published in an HTML page's markup or metadata. */
internal object PublicMedia {
    data class Page(val files: List<MediaSource>, val catalog: List<MediaSource>)

    fun read(doc: Document, page: String, title: String): Page {
        val results = mutableListOf<MediaSource>()
        val declared = mutableListOf<MediaSource>()
        val declaredUrls = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        val host = hostOf(page)

        fun add(name: String, choices: List<MediaChoice>) {
            val unique = choices.filter { seen.add(it.url) }
            if (unique.isNotEmpty()) results += MediaSource(name, host, unique)
        }

        for (element in doc.select("video, audio").take(36)) {
            val kind = if (element.normalName() == "video") MediaKind.VIDEO else MediaKind.AUDIO
            val sources = listOf(element) + element.select("source")
            val choices = sources.mapNotNull { source ->
                direct(source.absUrl("src"), page, kind, source.attr("type"),
                    source.takeIf { it != element }?.attr("height")?.toIntOrNull())
            }
            add(element.attr("title").ifBlank { if (results.isEmpty()) title else "$title - ${results.size + 1}" }, choices)
        }
        val players = results.toList()

        fun metadata(name: String) = doc.selectFirst("meta[property=$name]")?.attr("content").orEmpty()
        for ((kind, prefix) in listOf(MediaKind.VIDEO to "og:video", MediaKind.AUDIO to "og:audio")) {
            val choices = doc.select("meta[property=$prefix], meta[property=$prefix:url], meta[property=$prefix:secure_url]")
                .mapNotNull { direct(it.absUrl("content"), page, kind,
                    metadata("$prefix:type"), metadata("$prefix:height").toIntOrNull()) }
            add(title, choices)
        }

        fun readJson(value: Any?, depth: Int) {
            if (depth > 8 || declared.size >= 36) return
            when (value) {
                is JSONArray -> for (index in 0 until minOf(value.length(), 50)) {
                    readJson(value.opt(index), depth + 1)
                }
                is JSONObject -> {
                    val types = value.optJSONArray("@type")?.let { array ->
                        (0 until array.length()).map { array.optString(it) }
                    } ?: listOf(value.optString("@type"))
                    val kind = when {
                        types.any { it.substringAfterLast('/') == "VideoObject" } -> MediaKind.VIDEO
                        types.any { it.substringAfterLast('/') == "AudioObject" } -> MediaKind.AUDIO
                        types.any { it.substringAfterLast('/') == "ImageObject" } -> MediaKind.IMAGE
                        else -> null
                    }
                    if (kind != null) {
                        val choice = direct(value.optString("contentUrl"), page, kind,
                            value.optString("encodingFormat"), value.optString("height").toIntOrNull())
                        if (choice != null && declaredUrls.add(choice.url)) {
                            val name = value.optString("name").ifBlank { "$title - ${declared.size + 1}" }
                            declared += MediaSource(name, host, listOf(choice))
                        }
                    }
                    for (key in listOf("@graph", "mainEntity", "video", "audio", "itemListElement", "item",
                        "associatedMedia", "hasPart")) {
                        readJson(value.opt(key), depth + 1)
                    }
                }
            }
        }

        for (script in doc.select("script[type=application/ld+json]").take(24)) {
            val json = runCatching { JSONTokener(script.data()).nextValue() }.getOrNull()
            readJson(json, 0)
        }
        for (source in declared) add(source.title, source.choices)
        val catalog = when {
            declared.size > 1 -> declared
            players.size > 1 -> players
            else -> emptyList()
        }
        return Page(results, catalog)
    }

    private fun direct(address: String, page: String, kind: MediaKind, mime: String, height: Int?): MediaChoice? {
        if (address.isBlank()) return null
        val url = runCatching { URI(page).resolve(address).toString() }.getOrNull()?.let(::httpLink) ?: return null
        if (url == page) return null
        val file = mediaFile(mime, URI(url).path)
        if (file?.kind != kind && (file != null || kind != MediaKind.IMAGE)) return null
        val label = height?.takeIf { kind == MediaKind.VIDEO && it in 1..16_384 }?.let { "${it}p" } ?: "File asli"
        val extension = file?.extension.orEmpty()
        return MediaChoice(kind, label, extension.takeIf(String::isNotEmpty)?.formatLabel() ?: "Format sumber",
            url, extension, referer = page)
    }
}
