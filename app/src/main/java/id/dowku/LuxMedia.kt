package id.dowku

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI

internal object LuxMedia {
    private val platforms = setOf("instagram.com", "facebook.com", "tiktok.com", "bilibili.com", "b23.tv")
    private val resolution = Regex("""(\d{3,5})p(?:(\d{2,3})(?!\d))?""", RegexOption.IGNORE_CASE)

    fun inspect(context: Context, page: String, check: () -> Unit): List<MediaSource> {
        val host = URI(page).host.lowercase()
        if (platforms.none { host == it || host.endsWith(".$it") }) return emptyList()
        val helper = File(context.applicationInfo.nativeLibraryDir, "libdowku_lux.so")
        val network = context.getSystemService(ConnectivityManager::class.java)
        val links = network.activeNetwork?.let(network::getLinkProperties)
        val command = ProcessBuilder(helper.absolutePath, page)
        command.environment().apply {
            if (links?.isPrivateDnsActive != true) {
                this["DOWKU_DNS"] = links?.dnsServers.orEmpty().mapNotNull { it.hostAddress }.joinToString(" ")
            }
            this["SSL_CERT_DIR"] = "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts"
        }
        val output = LocalCommand.run(command, check, timeoutMs = 18_000)
        val json = output.lineSequence().lastOrNull { it.startsWith("[") } ?: return emptyList()
        val entries = JSONArray(json)
        val sources = (0 until minOf(entries.length(), 100)).flatMap { index ->
            val data = entries.optJSONObject(index) ?: return@flatMap emptyList()
            read(data, page)
        }
        // The Instagram embed extractor also returns a lone cover when the carousel data is absent.
        if (SocialGallery.instagramId(page) == null) return sources
        if (sources.singleOrNull()?.choices?.all { it.kind == MediaKind.IMAGE } == true) return emptyList()
        return sources.mapNotNull { source ->
            val choices = source.choices.mapNotNull photo@{ choice ->
                if (choice.kind != MediaKind.IMAGE) return@photo choice
                val rendition = InstagramPhoto.rendition(choice.url)
                if (rendition.crop?.changesFrame(rendition.source) == true) return@photo null
                choice.copy(imageSourceWidth = rendition.source?.width ?: 0,
                    imageSourceHeight = rendition.source?.height ?: 0)
            }
            source.copy(choices = choices).takeIf { choices.isNotEmpty() }
        }
    }

    private fun read(data: JSONObject, page: String): List<MediaSource> {
        val host = hostOf(page)
        val title = data.optString("title").ifBlank { host }
        val streams = data.optJSONObject("streams") ?: return emptyList()
        val choices = mutableListOf<MediaChoice>()
        val carousel = data.optString("type") == "image"
        val streamKeys = streams.keys().asSequence().sortedWith(compareBy<String> { !it.endsWith("-7") }.thenBy { it })
        for (key in streamKeys.take(80)) {
            val stream = streams.optJSONObject(key) ?: continue
            val rawParts = stream.optJSONArray("parts") ?: continue
            val parts = (0 until minOf(rawParts.length(), 100)).map { part -> rawParts.optJSONObject(part)?.let(::readPart) }
            val media = parts.firstOrNull() ?: continue
            if (carousel) {
                for (part in parts.filterNotNull()) choices += choice(part, page, "File asli")
            } else {
                val match = resolution.find(stream.optString("quality"))
                val label = if (match != null) {
                    val fps = match.groupValues[2]
                    match.groupValues[1] + "p" + if (fps.isEmpty()) "" else " · $fps fps"
                } else {
                    stream.optString("quality").takeIf { it.lowercase() in setOf("hd", "sd") }
                        ?.uppercase() ?: "File asli"
                }
                val audio = parts.getOrNull(1)
                if (stream.optBoolean("NeedMux")) {
                    if (parts.size != 2 || media.file.extension != "mp4" || audio?.file?.extension != "m4a") continue
                    choices += choice(media, page, label).copy(mode = TransferMode.HTTP_MUX,
                        audioUrl = audio.url, audioAlternates = audio.alternates)
                } else if (parts.size == 1) {
                    choices += choice(media, page, label)
                }
            }
        }
        return if (carousel) {
            choices.distinctBy { it.url }.mapIndexed { index, choice ->
                MediaSource(if (choices.size == 1) title else "$title - ${index + 1}", host, listOf(choice))
            }
        } else {
            val formats = choices.sortedWith(compareByDescending<MediaChoice> {
                resolution.find(it.label)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }.thenByDescending { it.label.contains(" fps") }.thenByDescending { it.label == "HD" })
                .distinctBy { Triple(it.label, it.kind, it.extension) }
            if (formats.isEmpty()) emptyList() else listOf(MediaSource(title, host, formats))
        }
    }

    private fun choice(part: Part, page: String, label: String) = MediaChoice(
        part.file.kind, label, part.file.extension.formatLabel(), part.url, part.file.extension, referer = page,
        urlAlternates = part.alternates
    )

    private fun readPart(data: JSONObject): Part? {
        val url = httpLink(data.optString("url")) ?: return null
        val file = mediaFile("", "media.${data.optString("ext")}") ?: mediaFile("", URI(url).path) ?: return null
        return Part(url, file, data.optJSONArray("backup_urls").httpLinks())
    }

    private data class Part(val url: String, val file: MediaFile, val alternates: List<String>)
}
