package id.dowku

import java.net.URI

internal object PostAudio {
    fun choice(address: String, page: String, declaredMime: String = ""): MediaChoice? {
        val url = httpLink(address) ?: return null
        val path = URI(url).path
        val source = mediaFile("", path)?.takeIf { it.kind == MediaKind.AUDIO }
            ?: mediaFile(declaredMime, path)?.takeIf { it.kind == MediaKind.AUDIO }
            ?: return null
        if (source.extension == "m4a") {
            // Some CDNs serve audio-only MP4 as video/mp4; FFmpeg checks the actual audio stream.
            return MediaChoice(MediaKind.AUDIO, "M4A", "Audio sumber", url, "m4a",
                mode = TransferMode.HTTP_AUDIO, referer = page, sourceExtension = "m4a")
        }
        return MediaChoice(MediaKind.AUDIO, "Audio asli", source.extension.formatLabel(), url, source.extension,
            referer = page)
    }

    fun source(name: String, page: String, choices: List<MediaChoice>): MediaSource? =
        choices.distinctBy { it.url }.takeIf { it.isNotEmpty() }?.let {
            MediaSource(name.ifBlank { "Audio postingan" }, hostOf(page), it)
        }
}
