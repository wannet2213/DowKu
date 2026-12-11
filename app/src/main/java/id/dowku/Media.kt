package id.dowku

import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

enum class MediaKind(val label: String) {
    VIDEO("Video"), AUDIO("Audio"), IMAGE("Gambar")
}

enum class TransferMode { DIRECT, VIDEO, AUDIO, CONVERT_AUDIO, AUTO, HTTP_MUX, HTTP_AUDIO }

data class MediaChoice(
    val kind: MediaKind,
    val label: String,
    val detail: String,
    val url: String,
    val extension: String,
    val mode: TransferMode = TransferMode.DIRECT,
    val format: String = "",
    val referer: String = "",
    val playlistIndex: Int = 0,
    val expectedId: String = "",
    val audioUrl: String = "",
    val sourceExtension: String = "",
    val urlAlternates: List<String> = emptyList(),
    val audioAlternates: List<String> = emptyList(),
    val imageSourceWidth: Int = 0,
    val imageSourceHeight: Int = 0
) {
    fun toJson() = JSONObject()
        .put("kind", kind.name).put("label", label).put("detail", detail)
        .put("url", url).put("extension", extension).put("mode", mode.name)
        .put("format", format).put("referer", referer).put("playlistIndex", playlistIndex)
        .put("expectedId", expectedId)
        .put("audioUrl", audioUrl).put("sourceExtension", sourceExtension)
        .put("urlAlternates", JSONArray(urlAlternates)).put("audioAlternates", JSONArray(audioAlternates))
        .put("imageSourceWidth", imageSourceWidth).put("imageSourceHeight", imageSourceHeight)

    companion object {
        fun fromJson(json: JSONObject) = MediaChoice(
            MediaKind.valueOf(json.getString("kind")), json.getString("label"),
            json.getString("detail"), json.getString("url"), json.optString("extension"),
            TransferMode.valueOf(json.getString("mode")), json.optString("format"),
            json.optString("referer"), json.optInt("playlistIndex"), json.optString("expectedId"),
            json.optString("audioUrl"), json.optString("sourceExtension"),
            json.optJSONArray("urlAlternates").httpLinks(), json.optJSONArray("audioAlternates").httpLinks(),
            json.optInt("imageSourceWidth"), json.optInt("imageSourceHeight")
        )
    }
}

internal fun JSONArray?.httpLinks(): List<String> =
    (0 until minOf(this?.length() ?: 0, 8)).mapNotNull { index -> this?.optString(index)?.let(::httpLink) }

sealed interface MediaResult

data class MediaSource(val title: String, val host: String, val choices: List<MediaChoice>) : MediaResult

data class MediaCollection(val title: String, val host: String, val items: List<MediaItem>) : MediaResult {
    val hasAudioOptions get() = items.any { it.canConvertToMp3 }
}

data class MediaTarget(val url: String, val playlistIndex: Int = 0, val expectedId: String = "")

data class MediaItem(val title: String, val target: MediaTarget, val source: MediaSource? = null) {
    val canConvertToMp3 get() = source == null || source.mp3Choice() != null

    fun batchChoice(audioOnly: Boolean): MediaChoice? {
        if (source != null) return if (audioOnly) source.mp3Choice() else source.choices.first()
        return MediaChoice(
            if (audioOnly) MediaKind.AUDIO else MediaKind.VIDEO, "", "", target.url,
            if (audioOnly) "mp3" else "", TransferMode.AUTO,
            playlistIndex = target.playlistIndex, expectedId = target.expectedId
        )
    }
}

fun MediaSource.mp3Choice(): MediaChoice? = choices.firstOrNull {
    it.kind == MediaKind.AUDIO && it.extension == "mp3"
}

class MediaException(message: String) : Exception(message)

private val embeddedUrl = Regex("""https?://[^\s<>"\u0000-\u001f]+""", RegexOption.IGNORE_CASE)

fun linkFrom(text: String): String? {
    val input = text.trim()
    return httpLink(input) ?: embeddedUrl.findAll(input).map { match ->
        httpLink(match.value.trimEnd('.', ',', ';', '!', ')', ']', '}'))
    }.firstOrNull { it != null }
}

fun httpLink(value: String): String? {
    if (value.length !in 1..8192) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme !in setOf("http", "https") || uri.host == null || uri.rawUserInfo != null) return null
    if (uri.port != -1 && uri.port !in 1..65535) return null
    return uri.toASCIIString().substringBefore('#')
}

fun hostOf(url: String): String = URI(url).host.removePrefix("www.")

private val mediaMimes = mapOf(
    "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png",
    "gif" to "image/gif", "webp" to "image/webp", "avif" to "image/avif",
    "bmp" to "image/bmp", "heic" to "image/heic", "heif" to "image/heif",
    "tif" to "image/tiff", "tiff" to "image/tiff", "jxl" to "image/jxl",
    "mp4" to "video/mp4", "webm" to "video/webm", "mkv" to "video/x-matroska",
    "mov" to "video/quicktime", "avi" to "video/x-msvideo", "mpeg" to "video/mpeg",
    "mpg" to "video/mpeg", "m4v" to "video/x-m4v", "3gp" to "video/3gpp",
    "flv" to "video/x-flv", "ts" to "video/mp2t",
    "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac",
    "opus" to "audio/opus", "ogg" to "audio/ogg", "oga" to "audio/ogg",
    "wav" to "audio/wav", "flac" to "audio/flac", "weba" to "audio/webm",
    "aiff" to "audio/aiff", "wma" to "audio/x-ms-wma", "mka" to "audio/x-matroska"
)

fun fileExtension(name: String): String =
    name.substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf { it in mediaMimes }.orEmpty()

data class MediaFile(val extension: String, val mime: String, val kind: MediaKind)

fun mediaFile(contentType: String, name: String): MediaFile? {
    val mime = when (val normalized = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)) {
        "image/jpg", "image/pjpeg" -> "image/jpeg"
        "image/x-png" -> "image/png"
        "audio/x-wav", "audio/wave", "audio/vnd.wave" -> "audio/wav"
        "audio/x-flac" -> "audio/flac"
        "audio/x-m4a" -> "audio/mp4"
        "audio/mp3", "audio/x-mpeg" -> "audio/mpeg"
        else -> normalized
    }
    val extension = fileExtension(name)
    val filenameMime = mediaMimes[extension]
    val actualMime = when (mime) {
        "", "application/octet-stream", "binary/octet-stream", "application/download",
        "application/force-download" -> filenameMime
        "application/ogg" -> filenameMime ?: "audio/ogg"
        else -> mime
    } ?: return null

    val availableExtension = when {
        actualMime == filenameMime -> extension
        else -> mediaMimes.entries.firstOrNull { it.value == actualMime }?.key
    } ?: return null
    val kind = when (actualMime.substringBefore('/')) {
        "video" -> MediaKind.VIDEO
        "audio" -> MediaKind.AUDIO
        "image" -> MediaKind.IMAGE
        else -> return null
    }
    return MediaFile(availableExtension, actualMime, kind)
}

fun mimeFor(extension: String, kind: MediaKind): String {
    if (kind == MediaKind.AUDIO && extension == "webm") return "audio/webm"
    if (kind == MediaKind.AUDIO && extension == "mp4") return "audio/mp4"
    if (kind == MediaKind.AUDIO && extension == "mkv") return "audio/x-matroska"
    return mediaMimes[extension] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        ?: "application/octet-stream"
}

fun String.formatLabel(): String = uppercase(Locale.ROOT)

fun safeFileName(title: String, extension: String): String {
    val clean = title.replace(Regex("""[\p{C}/\\:*?"<>|]"""), " ")
        .replace(Regex("\\s+"), " ").trim().trim('.', ' ')
    val stem = if (clean.endsWith(".$extension", ignoreCase = true)) clean.substringBeforeLast('.') else clean
    val limit = stem.codePointCount(0, stem.length).coerceAtMost(55)
    return stem.substring(0, stem.offsetByCodePoints(0, limit)).trimEnd().ifEmpty { "Dowku" } + ".$extension"
}
