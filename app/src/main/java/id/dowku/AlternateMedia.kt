package id.dowku

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal object AlternateMedia {
    val audioCodecs = mapOf(
        "mp3" to "libmp3lame", "m4a" to "aac", "opus" to "libopus", "flac" to "flac", "wav" to "pcm_s16le"
    )
    private val resolution = Regex("""\b\d+p\b""")
    private val frameRate = Regex("""\b\d+ fps\b""")
    private val bitrate = Regex("""\b\d+ kbps\b""")

    fun sources(context: Context, url: String, http: HttpInspection?, check: () -> Unit) = sequence {
        if (http != null && http.embedded.isNotEmpty()) yield(http.embedded)
        val page = http?.url?.takeUnless {
            SocialGallery.instagramId(url) != null && SocialGallery.instagramId(it) == null
        } ?: url
        val platform = attempt(check) { LuxMedia.inspect(context, page, check) }.orEmpty()
        if (platform.isNotEmpty()) yield(platform)
    }

    fun withConversions(source: MediaSource): MediaSource {
        val original = source.choices.firstOrNull { it.kind == MediaKind.AUDIO }
            ?: source.choices.firstOrNull { it.kind == MediaKind.VIDEO } ?: return source
        return source.copy(choices = source.choices + audioCodecs.keys.mapNotNull { extension ->
            convert(original, extension)?.takeUnless { choice ->
                source.choices.any { it.kind == MediaKind.AUDIO && it.extension == choice.extension }
            }
        })
    }

    fun matching(sources: List<MediaSource>, selected: MediaChoice): MediaChoice? {
        // A page with multiple possible items cannot identify the selected download.
        val source = sources.singleOrNull { candidate -> candidate.choices.any { it.kind == selected.kind ||
            (selected.mode == TransferMode.CONVERT_AUDIO && it.kind == MediaKind.VIDEO) } } ?: return null
        val choices = source.choices
        if (selected.mode == TransferMode.CONVERT_AUDIO) {
            val original = choices.firstOrNull { it.kind == MediaKind.AUDIO }
                ?: choices.firstOrNull { it.kind == MediaKind.VIDEO }
            return original?.let { convert(it, selected.extension) }
        }
        return choices.firstOrNull { candidate ->
            candidate.kind == selected.kind && candidate.extension == selected.extension &&
                compatible(resolution, selected.label, candidate.label) &&
                compatible(frameRate, selected.label, candidate.label) &&
                matches(bitrate, selected.detail, candidate.detail)
        }
    }

    private fun compatible(pattern: Regex, selected: String, candidate: String): Boolean =
        pattern.find(candidate) == null || matches(pattern, selected, candidate)

    private fun matches(pattern: Regex, selected: String, candidate: String): Boolean =
        pattern.find(selected)?.value?.let { it == pattern.find(candidate)?.value } ?: true

    private fun convert(original: MediaChoice, extension: String): MediaChoice? {
        if (extension !in audioCodecs) return null
        return original.copy(
            kind = MediaKind.AUDIO, label = extension.formatLabel(), detail = "Konversi audio",
            url = original.audioUrl.ifEmpty { original.url }, extension = extension,
            mode = TransferMode.HTTP_AUDIO, audioUrl = "",
            sourceExtension = if (original.audioUrl.isNotEmpty()) "m4a"
                else original.sourceExtension.ifEmpty { original.extension },
            urlAlternates = if (original.audioUrl.isNotEmpty()) original.audioAlternates else original.urlAlternates,
            audioAlternates = emptyList()
        )
    }

    fun download(context: Context, choice: MediaChoice, directory: File, check: () -> Unit, progress: (Int) -> Unit): File {
        if (choice.mode == TransferMode.DIRECT) {
            return HttpTransfer(choice, directory, check, progress).download()
        }
        val inputExtension = if (choice.mode == TransferMode.HTTP_AUDIO) choice.sourceExtension else choice.extension
        val inputKind = mediaFile("", "media.$inputExtension")?.kind ?: throw IOException("Unknown media input")
        val mux = choice.mode == TransferMode.HTTP_MUX
        val inputProgress = if (mux) 65 else 94
        val main = choice.copy(kind = inputKind, extension = inputExtension, mode = TransferMode.DIRECT)
        val videoOrAudio = input(directory, "source", main, check) {
            progress(it * inputProgress / 100)
        }
        val output = File(directory, "result.${choice.extension}")
        val arguments = if (mux) {
            val companion = choice.copy(kind = MediaKind.AUDIO, url = choice.audioUrl, extension = "m4a",
                mode = TransferMode.DIRECT, urlAlternates = choice.audioAlternates)
            val audio = input(directory, "audio", companion, check) {
                progress(58 + it * 35 / 100)
            }
            listOf("-protocol_whitelist", "file", "-i", audio.absolutePath, "-map", "0:v:0", "-map", "1:a:0", "-c", "copy")
        } else {
            val codec = audioCodecs[choice.extension] ?: throw IOException("Unknown audio format")
            val sourceCodec = if (inputExtension == "m4a" && choice.extension == "m4a") attempt(check) {
                LocalCommand.run(ffmpegCommand(context, "libffprobe.so", listOf(
                    "-v", "error", "-protocol_whitelist", "file", "-select_streams", "a:0",
                    "-show_entries", "stream=codec_name", "-of", "csv=p=0", videoOrAudio.absolutePath
                )), check, timeoutMs = 10_000).trim()
            } else null
            val quality = if (choice.extension == "mp3") listOf("-q:a", "0") else emptyList()
            listOf("-map", "0:a:0", "-c:a", if (sourceCodec == codec) "copy" else codec) + quality
        }
        val builder = ffmpegCommand(context, "libffmpeg.so", listOf(
            "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
            "-protocol_whitelist", "file", "-i", videoOrAudio.absolutePath
        ) + arguments + output.absolutePath)
        try {
            LocalCommand.run(builder, check)
            if (output.length() == 0L) throw IOException("FFmpeg generated an empty file")
        } catch (error: Exception) {
            output.delete()
            throw error
        }
        return output
    }

    fun verify(context: Context, selected: MediaChoice, output: File, check: () -> Unit) {
        if (output.extension != selected.extension) throw MediaException("Format cadangan berbeda dari pilihan.")
        if (selected.kind != MediaKind.VIDEO) return
        val command = ffmpegCommand(context, "libffprobe.so", listOf(
            "-v", "error", "-protocol_whitelist", "file",
            "-show_entries", "stream=codec_type,height,avg_frame_rate:stream_disposition=attached_pic",
            "-of", "json", output.absolutePath
        ))
        val streams = JSONObject(LocalCommand.run(command, check, timeoutMs = 10_000)).getJSONArray("streams")
        val tracks = (0 until streams.length()).mapNotNull(streams::optJSONObject)
        val video = tracks.firstOrNull {
            it.optString("codec_type") == "video" && it.optJSONObject("disposition")?.optInt("attached_pic") != 1
        } ?: throw MediaException("File cadangan tidak memiliki video.")
        val hasAudio = tracks.any { it.optString("codec_type") == "audio" }
        if (hasAudio == selected.detail.contains("Tanpa audio")) {
            throw MediaException("Trek audio video cadangan berbeda dari pilihan.")
        }
        val height = resolution.find(selected.label)?.value?.removeSuffix("p")?.toInt()
        if (height != null && video.optInt("height") != height) {
            throw MediaException("Resolusi cadangan berbeda dari pilihan.")
        }
        val fps = frameRate.find(selected.label)?.value?.removeSuffix(" fps")?.toInt() ?: return
        val rate = video.optString("avg_frame_rate").split('/')
        val denominator = rate.getOrNull(1)?.toDoubleOrNull()
        val numerator = rate.firstOrNull()?.toDoubleOrNull()
        if (numerator == null || denominator == null || denominator <= 0 || (numerator / denominator).toInt() != fps) {
            throw MediaException("Laju bingkai cadangan berbeda dari pilihan.")
        }
    }

    private fun ffmpegCommand(context: Context, program: String, arguments: List<String>): ProcessBuilder {
        MediaEngine.initialize(context)
        val native = File(context.applicationInfo.nativeLibraryDir, program)
        val packages = File(context.noBackupFilesDir, "${YoutubeDL.baseName}/packages")
        return ProcessBuilder(listOf(native.absolutePath) + arguments).apply {
            environment()["LD_LIBRARY_PATH"] =
                "${File(packages, "python/usr/lib").absolutePath}:${File(packages, "ffmpeg/usr/lib").absolutePath}"
        }
    }

    private fun input(
        directory: File, name: String, choice: MediaChoice, check: () -> Unit, progress: (Int) -> Unit
    ): File {
        check()
        val segment = File(directory, name)
        if (!segment.mkdirs() && !segment.isDirectory) throw IOException("Could not create media input folder")
        return HttpTransfer(choice, segment, check, progress, allowMp4Audio = true).download()
    }

    fun <T> attempt(check: () -> Unit, action: () -> T): T? = try {
        action()
    } catch (error: InterruptedException) {
        throw error
    } catch (_: Exception) {
        check()
        null
    }
}
