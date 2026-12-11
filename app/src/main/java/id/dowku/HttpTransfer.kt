package id.dowku

import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal class HttpRangeRejected : IOException("Server rejected the byte range")

internal class HttpTransfer(
    private val choice: MediaChoice,
    private val directory: File,
    private val check: () -> Unit,
    private val progress: (Int) -> Unit,
    private val allowMp4Audio: Boolean = false
) {
    private val manifest = AtomicFile(File(directory, "ranges.json"))
    private val assembling = File(directory, "assembling.part")

    fun download(): File {
        val urls = (listOf(choice.url) + choice.urlAlternates).distinct()
        for (url in urls) {
            check()
            try {
                val rendition = if (choice.kind == MediaKind.IMAGE &&
                    (SocialGallery.instagramId(choice.referer) != null || InstagramPhoto.isInstagramDelivery(url))
                ) InstagramPhoto.rendition(url) else null
                val source = InstagramPhoto.Size.from(choice.imageSourceWidth, choice.imageSourceHeight) ?: rendition?.source
                if (rendition?.crop?.changesFrame(source) == true) {
                    throw MediaException("Tautan ini hanya menyediakan foto yang sudah dipotong.")
                }
                val file = downloadFrom(url)
                if (source != null && choice.kind == MediaKind.IMAGE) InstagramPhoto.verify(file, source)
                return file
            } catch (error: Exception) {
                check()
                if (url == urls.last() || !MediaEngine.canUseAlternate(error)) throw error
            }
        }
        throw IOException("No download source")
    }

    private fun downloadFrom(url: String): File {
        val ranges = try {
            HttpMedia.withConnection(url, choice.referer, mapOf(
                "Range" to "bytes=0-0", "Accept-Encoding" to "identity"
            )) { connection ->
                check()
                if (connection.responseCode == HttpURLConnection.HTTP_OK) return stream(connection)
                plan(connection)
            }
        } catch (_: HttpRangeRejected) {
            null
        }

        if (ranges != null) {
            try {
                return downloadRanges(ranges)
            } catch (_: HttpRangeRejected) {
                check()
                // The resource changed or a server ignored one of the range requests.
                discardRanges()
            }
        }
        return HttpMedia.withConnection(url, choice.referer) { stream(it) }
    }

    private fun plan(connection: HttpURLConnection): RangePlan? {
        val range = contentRange(connection) ?: return null
        if (connection.responseCode != HttpURLConnection.HTTP_PARTIAL ||
            range.start != 0L || range.end != 0L || !unencoded(connection)) return null
        val validator = ResourceValidator.read(connection) ?: return null
        val extension = runCatching { selectMedia(connection).extension }.getOrNull() ?: return null
        return RangePlan(connection.url.toString(), extension, range.total, validator)
    }

    private fun selectMedia(connection: HttpURLConnection): MediaFile {
        val name = HttpMedia.filename(connection).takeIf { fileExtension(it).isNotEmpty() }
            ?: "media.${choice.extension}"
        val file = mediaFile(connection.contentType.orEmpty(), name)
        // Some DASH servers label fragmented AAC as video/mp4. FFmpeg verifies the audio track.
        if (allowMp4Audio && choice.kind == MediaKind.AUDIO && choice.extension == "m4a" && file?.mime == "video/mp4") {
            return MediaFile("m4a", "audio/mp4", MediaKind.AUDIO)
        }
        return file?.takeIf { it.kind == choice.kind }
            ?: throw MediaException("Tautan ini tidak lagi mengarah ke file ${choice.kind.label.lowercase(Locale.ROOT)}.")
    }

    private fun stream(connection: HttpURLConnection): File {
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("Incomplete HTTP response")
        val file = selectMedia(connection)
        discardRanges()
        val total = connection.contentLengthLong
        try {
            val bytes = connection.inputStream.use { input ->
                assembling.outputStream().use { output ->
                    copy(input, output, total.takeIf { it >= 0 } ?: Long.MAX_VALUE) { publishProgress(it, total) }
                }
            }
            if (bytes == 0L || (total >= 0 && bytes != total)) throw IOException("Incomplete download")
            check()
            return finishFile(file.extension)
        } finally {
            assembling.delete()
        }
    }

    private fun downloadRanges(plan: RangePlan): File {
        val signature = plan.signature()
        val previous = if (manifest.baseFile.exists()) {
            runCatching { JSONObject(manifest.readFully().decodeToString()) }.getOrNull()
        } else null
        if (previous == null || signature.keys().asSequence().any { signature.get(it) != previous.opt(it) }) {
            discardRanges()
            val stream = manifest.startWrite()
            try {
                stream.write(signature.toString().encodeToByteArray())
                manifest.finishWrite(stream)
            } catch (error: Exception) {
                manifest.failWrite(stream)
                throw error
            }
        }

        val output = File(directory, "media.${plan.extension}")
        if (output.isFile && output.length() == plan.length) return output
        val segments = plan.segments(directory)
        for (segment in segments) {
            if (segment.file.length() > segment.length && !segment.file.delete()) throw IOException("Invalid range file")
        }
        val downloaded = AtomicLong(segments.sumOf { it.file.length() })
        publishProgress(downloaded.get(), plan.length)
        val remaining = segments.filter { it.file.length() < it.length }
        if (remaining.isNotEmpty()) {
            val workers = Executors.newFixedThreadPool(remaining.size)
            val completion = ExecutorCompletionService<Unit>(workers)
            try {
                for (segment in remaining) completion.submit {
                    downloadSegment(plan, segment) { delta ->
                        publishProgress(downloaded.addAndGet(delta), plan.length)
                    }
                }
                repeat(remaining.size) { completion.take().get() }
            } catch (error: ExecutionException) {
                throw (error.cause as? Exception ?: error)
            } finally {
                workers.shutdownNow()
                awaitWorkers(workers)
            }
        }
        check()
        assembling.outputStream().buffered().use { outputStream ->
            for (segment in segments) {
                if (segment.file.length() != segment.length) throw IOException("Incomplete segment")
                segment.file.inputStream().use { copy(it, outputStream, segment.length) {} }
            }
        }
        if (assembling.length() != plan.length) throw IOException("Incomplete file")
        check()
        return finishFile(plan.extension).also { segments.forEach { segment -> segment.file.delete() } }
    }

    private fun downloadSegment(plan: RangePlan, segment: Segment, progress: (Long) -> Unit) {
        val start = segment.start + segment.file.length()
        val requested = ByteRange(start, segment.end, plan.length)
        HttpMedia.withConnection(plan.url, choice.referer, mapOf(
            "Range" to "bytes=$start-${segment.end}",
            "If-Range" to plan.validator.value,
            "Accept-Encoding" to "identity"
        )) { connection ->
            val echoedValidator = connection.getHeaderField(plan.validator.header)
            val contentLength = connection.contentLengthLong
            if (connection.responseCode != HttpURLConnection.HTTP_PARTIAL ||
                connection.url.toString() != plan.url || !unencoded(connection) ||
                contentRange(connection) != requested ||
                (contentLength >= 0 && contentLength != requested.length) ||
                (echoedValidator != null && echoedValidator != plan.validator.value)
            ) throw HttpRangeRejected()

            val received = connection.inputStream.use { input ->
                segment.file.outputStreamForAppend().use { output ->
                    var written = 0L
                    copy(input, output, requested.length) {
                        progress(it - written)
                        written = it
                    }
                }
            }
            if (received != requested.length) throw IOException("Incomplete segment")
        }
    }

    private fun copy(input: InputStream, output: OutputStream, limit: Long, progress: (Long) -> Unit): Long {
        var total = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            check()
            val size = input.read(buffer)
            if (size < 0) return total
            check()
            if (size > limit - total) throw HttpRangeRejected()
            output.write(buffer, 0, size)
            total += size
            progress(total)
        }
    }

    private fun publishProgress(bytes: Long, total: Long) {
        if (total > 0) progress((bytes.toDouble() * 95 / total).toInt().coerceIn(0, 95))
    }

    private fun finishFile(extension: String): File =
        File(directory, "media.$extension").also {
            if (!assembling.renameTo(it)) throw IOException("Could not finish download")
        }

    private fun discardRanges() {
        // The transfer owns this directory and all segment workers have stopped.
        manifest.delete()
        directory.listFiles()?.forEach { if (!it.delete()) throw IOException("Could not discard old download data") }
    }

    private fun awaitWorkers(workers: java.util.concurrent.ExecutorService) {
        var interrupted = Thread.interrupted()
        while (!workers.isTerminated) {
            try {
                workers.awaitTermination(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun File.outputStreamForAppend() = java.io.FileOutputStream(this, true)

    private data class ByteRange(val start: Long, val end: Long, val total: Long) {
        val length get() = end - start + 1
    }

    private data class Segment(val file: File, val start: Long, val end: Long) {
        val length get() = end - start + 1
    }

    private data class RangePlan(
        val url: String, val extension: String, val length: Long, val validator: ResourceValidator
    ) {
        fun signature() = JSONObject().put("url", url).put("extension", extension).put("length", length.toString())
            .put("header", validator.header).put("value", validator.value).put("layout", 1)

        fun segments(directory: File): List<Segment> {
            val count = (1 + (length - 1) / SEGMENT_SIZE).coerceAtMost(4).toInt()
            val size = length / count
            return List(count) { index ->
                val end = if (index == count - 1) length - 1 else size * (index + 1) - 1
                Segment(File(directory, "range-$index.part"), size * index, end)
            }
        }
    }

    private data class ResourceValidator(val header: String, val value: String) {
        companion object {
            private val strongETag = Regex(""""[\x21\x23-\x7E\x80-\xFF]*"""")

            fun read(connection: HttpURLConnection): ResourceValidator? {
                val etag = connection.getHeaderField("ETag")
                if (etag != null) return etag.takeIf(strongETag::matches)?.let { ResourceValidator("ETag", it) }
                val modified = connection.getHeaderField("Last-Modified") ?: return null
                val lastModified = connection.lastModified
                val responseDate = connection.date
                // RFC 9110 allows Last-Modified as a strong validator under this condition.
                return if (lastModified > 0 && responseDate - lastModified >= 60_000L) {
                    ResourceValidator("Last-Modified", modified)
                } else null
            }
        }
    }

    companion object {
        private const val SEGMENT_SIZE = 2L * 1024 * 1024
        private val rangePattern = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)

        private fun contentRange(connection: HttpURLConnection): ByteRange? {
            val fields = rangePattern.matchEntire(connection.getHeaderField("Content-Range").orEmpty()) ?: return null
            val (first, last, total) = fields.destructured
            val start = first.toLongOrNull() ?: return null
            val end = last.toLongOrNull() ?: return null
            val length = total.toLongOrNull() ?: return null
            return if (start <= end && end < length) ByteRange(start, end, length) else null
        }

        private fun unencoded(connection: HttpURLConnection) =
            connection.contentEncoding?.equals("identity", ignoreCase = true) != false
    }
}
