package id.dowku

import android.content.Context
import android.util.AtomicFile
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

object MediaEngine {
    private val initializationLock = Any()
    private var initialized = false
    private val photoShortAudioWorker = Executors.newFixedThreadPool(2)
    private val formatId = Regex("[A-Za-z0-9._-]{1,80}")
    private val extensionPattern = Regex("[a-z0-9]{1,10}")
    private val webPageExtractors = setOf("Generic", "HTML5MediaEmbed")

    internal fun initialize(context: Context) = synchronized(initializationLock) {
        if (initialized) return@synchronized
        val app = context.applicationContext
        YtDlpTransfer.installBundledEngine(app)
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        initialized = true
    }

    fun inspect(context: Context, url: String): MediaResult {
        val http = runCatching { inspectHttp(context, url) }
        ensureNotInterrupted(http.exceptionOrNull())
        val inspected = http.getOrNull()
        val page = inspected?.url ?: url
        val instagramAudio = SocialGallery.instagramAudioId(url)
        if (instagramAudio != null) {
            inspected?.takeIf { it.direct?.kind == MediaKind.AUDIO }?.let { directSource(it, url) }?.let { return it }
            val unavailable = "File audio belum tersedia untuk akses publik di Instagram."
            if (inspected != null && SocialGallery.instagramAudioId(page) == instagramAudio) {
                if (inspected.published.isNotEmpty()) {
                    return fromPublished(inspected.published, inspected.title.ifBlank { "Audio Instagram" }, page)
                }
                if (inspected.title.isNotBlank()) throw MediaException("Audio terdeteksi sebagai “${inspected.title}”. $unavailable")
            }
            throw MediaException(unavailable)
        }
        inspected?.let { directSource(it, url) }?.let { return it }
        inspected?.postGallery?.let { return it }

        val target = MediaTarget(if (FacebookPost.sharedPost(url)) page else url)
        val instagram = SocialGallery.instagramId(page) ?: SocialGallery.instagramId(url)
        val published = inspected?.published.orEmpty()
        val visuals = published.filter { source -> source.choices.any { it.kind != MediaKind.AUDIO } }
        val tryPhotoEmbed = instagram != null && (URI(page).path.contains("/p/") || URI(url).path.contains("/p/")) &&
            (visuals.isEmpty() || visuals.singleOrNull()?.choices?.firstOrNull()?.let {
                it.kind == MediaKind.IMAGE && it.imageSourceWidth == 0
            } == true)
        if (instagram != null && (visuals.isEmpty() || tryPhotoEmbed)) {
            inspectSignedInPost(context, page, url, SiteWebSession.Platform.INSTAGRAM)?.let { return it }
        }
        if (tryPhotoEmbed) {
            val embed = instagramEmbed(instagram)
            if (embed != null && embed.published.isNotEmpty()) {
                val audio = published.filter { source -> source.choices.all { it.kind == MediaKind.AUDIO } }
                return fromPublished((embed.published + audio).distinctBy { it.choices.first().url }, embed.title, page)
            }
        }
        if (inspected != null && published.isNotEmpty()) return fromPublished(published, inspected.title, inspected.url)
        if (SiteWebSession.Platform.THREADS.allows(page) || SiteWebSession.Platform.THREADS.allows(url)) {
            inspectSignedInPost(context, page, url, SiteWebSession.Platform.THREADS)?.let { return it }
            val embedUrl = SocialGallery.threadsEmbedUrl(page) ?: SocialGallery.threadsEmbedUrl(url)
            val embed = embedUrl?.let {
                AlternateMedia.attempt({ ensureNotInterrupted() }) { HttpMedia.inspect(it) }
            }
            if (embed != null && embed.published.isNotEmpty()) {
                return fromPublished(embed.published, embed.title, page)
            }
            throw MediaException("Media Threads belum tersedia. Untuk postingan yang memerlukan login, tambahkan atau perbarui cookies.txt di Pengaturan.")
        }
        var protected = false
        var expectedItems = 0
        val extracted = runCatching {
            val info = extract(context, target, listEntries = true)
            protected = drmOnly(info)
            expectedItems = info.optInt("playlist_count", info.optJSONArray("entries")?.length() ?: 0)
            if (info.has("entries")) collectionFrom(context, info, target, inspected)
            else if (info.optString("extractor_key") in webPageExtractors && inspected != null && inspected.inlineImageCount > 0) {
                val media = sourceFrom(info, target, null)
                val items = listOf(MediaItem(media.title, target, media)) + imageItems(inspected)
                MediaCollection(inspected.title, hostOf(inspected.url), items)
            } else sourceFrom(info, target, inspected)
        }
        ensureNotInterrupted(extracted.exceptionOrNull())
        val primary = extracted.getOrNull()
        val primaryCount = when (primary) {
            is MediaCollection -> primary.items.size
            is MediaSource -> 1
            null -> 0
        }
        val mayHaveMore = primaryCount < expectedItems || (instagram != null && primaryCount == 1 &&
            URI(url).path.contains("/p/"))
        if (primary != null && !mayHaveMore) return primary
        if (!protected && canUseAlternate(extracted.exceptionOrNull())) {
            if (instagram != null && !tryPhotoEmbed) {
                val embed = instagramEmbed(instagram)
                if (embed != null && embed.published.size > primaryCount) {
                    return fromPublished(embed.published, embed.title, page)
                }
            }
            AlternateMedia.sources(context, target.url, inspected) { ensureNotInterrupted() }
                .firstOrNull { it.size > primaryCount }?.let { sources ->
                    return fromPublished(sources, inspected?.title ?: hostOf(url), page)
                }
        }
        primary?.let { return it }
        val isPhotoPost = instagram != null || SocialGallery.isSocialPost(page) || YouTubePostImages.postId(url) != null
        val episodeService = streamingService(page) ?: streamingService(url)
        inspected?.takeIf { it.images.isNotEmpty() && !isPhotoPost && episodeService == null }?.let {
            val host = hostOf(it.url)
            if (it.images.size == 1) return MediaSource(it.title, host, it.images.single().choices)
            return MediaCollection(it.title, host, imageItems(it))
        }

        val engineError = extracted.exceptionOrNull()
        if (episodeService != null) {
            if (protected) throw MediaException("Media dilindungi DRM.")
            if (inspected != null && canUseAlternate(engineError)) {
                throw MediaException("Video episode $episodeService tidak ditemukan dari tautan ini.")
            }
        }
        if (isPhotoPost && !protected) {
            throw MediaException("Platform belum menyediakan file media postingan ini untuk akses publik.")
        }
        if (!protected && FacebookPost.sharedPost(url)) {
            throw MediaException("File media Facebook belum tersedia untuk akses publik. Coba tautan postingan langsung.")
        }
        if (engineError is MediaException) throw engineError
        if (engineError?.message.orEmpty().contains("Unsupported URL", ignoreCase = true)) {
            val httpError = http.exceptionOrNull()
            if (httpError is MediaException) throw httpError
            throw MediaException("Media yang dapat diunduh tidak ditemukan. Coba tautan publik atau URL file langsung.")
        }
        throw MediaException(messageFor(engineError ?: http.exceptionOrNull(), true))
    }

    private fun streamingService(url: String): String? {
        val uri = URI(url)
        val host = uri.host.orEmpty().lowercase(Locale.ROOT).removePrefix("www.")
        val path = uri.path.orEmpty()
        return when {
            host in setOf("wetv.vip", "v.wetv.vip") &&
                ("/play/" in path || path.startsWith("/embed/")) -> "WeTV"
            host == "melolo.org" && (path.startsWith("/s/") || path.removeSuffix("/") == "/page/share-drama") -> "Melolo"
            else -> null
        }
    }

    private fun instagramEmbed(id: String): HttpInspection? = AlternateMedia.attempt({ ensureNotInterrupted() }) {
        HttpMedia.inspect("https://www.instagram.com/p/$id/embed/captioned/")
    }

    private fun inspectSignedInPost(
        context: Context, page: String, original: String, platform: SiteWebSession.Platform
    ): MediaResult? {
        val url = if (platform.allows(page)) page else original
        val result = AlternateMedia.attempt({ ensureNotInterrupted() }) {
            SiteWebSession.inspect(context, url, platform)
        } ?: return null
        return fromPublished(result.sources, result.title, result.page)
    }

    private fun inspectHttp(context: Context, url: String): HttpInspection {
        if (!YouTubePostImages.isPhotoShort(url)) return HttpMedia.inspect(url)
        val audio = photoShortAudioWorker.submit<MediaSource?> {
            AlternateMedia.attempt({ ensureNotInterrupted() }) { youtubePhotoShortAudio(context, url) }
        }
        try {
            return HttpMedia.inspect(url) { audio.get() }
        } finally {
            audio.cancel(true)
        }
    }

    private fun youtubePhotoShortAudio(context: Context, url: String): MediaSource? {
        val videoId = YouTubePostImages.resolveAudioVideoId(url) ?: return null
        val target = MediaTarget("https://www.youtube.com/watch?v=$videoId", expectedId = videoId)
        val audio = AlternateMedia.attempt({ ensureNotInterrupted() }) {
            photoShortAudioSource(extract(context, target, fastPhotoShort = true), target)
        }
        return audio ?: photoShortAudioSource(extract(context, target), target)
    }

    private fun photoShortAudioSource(info: JSONObject, target: MediaTarget): MediaSource? {
        if (info.optString("id") != target.expectedId || drmOnly(info)) return null
        val source = sourceFrom(info, target, null)
        val audio = source.choices.filter { it.kind == MediaKind.AUDIO }
        if (audio.isEmpty()) return null
        // The AAC track can be copied from the player's MP4 when no standalone audio format is listed.
        val originalAac = audio.firstOrNull { it.extension == "m4a" }?.takeIf { choice ->
            val formats = info.optJSONArray("formats")
            (0 until (formats?.length() ?: 0)).any { index ->
                val format = formats?.optJSONObject(index)
                format?.optString("format_id") == choice.format && format.optString("acodec").startsWith("mp4a.")
            }
        }
        val choices = if (audio.first().mode != TransferMode.CONVERT_AUDIO || originalAac == null) audio
            else listOf(originalAac.copy(label = "Audio asli", detail = "M4A")) + audio.filterNot { it == originalAac }
        return source.copy(title = "Audio Shorts - ${source.title.take(75)}", choices = choices)
    }

    private fun fromPublished(sources: List<MediaSource>, title: String, page: String): MediaResult {
        if (sources.size == 1) return AlternateMedia.withConversions(sources.single())
        return MediaCollection(title, hostOf(page), sources.map {
            val source = AlternateMedia.withConversions(it)
            MediaItem(source.title, MediaTarget(source.choices.first().url), source)
        })
    }

    fun inspectItem(context: Context, item: MediaItem): MediaSource =
        item.source ?: inspectTarget(context, item.target)

    fun resolveChoice(context: Context, choice: MediaChoice): MediaChoice {
        if (choice.mode != TransferMode.AUTO) return choice
        val source = inspectTarget(context, MediaTarget(choice.url, choice.playlistIndex, choice.expectedId))
        return if (choice.extension == "mp3") {
            source.mp3Choice() ?: throw MediaException("Item ini tidak menyediakan audio untuk dikonversi ke MP3.")
        } else source.choices.first()
    }

    private fun inspectTarget(context: Context, target: MediaTarget): MediaSource {
        if (target.playlistIndex == 0 && fileExtension(URI(target.url).path).isNotEmpty()) {
            val file = runCatching { HttpMedia.inspect(target.url) }
            ensureNotInterrupted(file.exceptionOrNull())
            file.getOrNull()?.let { directSource(it, target.url) }?.let { return it }
        }
        var protected = false
        val primary = runCatching {
            val info = extract(context, target)
            protected = drmOnly(info)
            itemSource(info, target)
        }
        ensureNotInterrupted(primary.exceptionOrNull())
        primary.getOrNull()?.let { return it }
        if (target.playlistIndex == 0 && target.expectedId.isEmpty() && !protected && canUseAlternate(primary.exceptionOrNull())) {
            val http = AlternateMedia.attempt({ ensureNotInterrupted() }) { HttpMedia.inspect(target.url) }
            http?.let { directSource(it, target.url) }?.let { return it }
            AlternateMedia.sources(context, target.url, http) { ensureNotInterrupted() }
                .firstNotNullOfOrNull { it.singleOrNull() }?.let { return AlternateMedia.withConversions(it) }
        }
        return primary.getOrThrow()
    }

    private fun itemSource(info: JSONObject, target: MediaTarget): MediaSource {
        val item = if (info.has("entries")) {
            val entries = info.optJSONArray("entries")
            if (entries?.length() == 1) entries.optJSONObject(0) else null
        } else info
        if (item == null || item.has("entries")) {
            throw MediaException("Item ini tidak dapat dibuka sebagai satu media.")
        }
        if (target.expectedId.isNotEmpty() && item.optString("id") != target.expectedId) {
            throw MediaException("Urutan media berubah. Periksa kembali tautan playlist.")
        }
        val scoped = if (info.has("entries") && target.playlistIndex == 0) {
            val index = item.optInt("playlist_index", 1).coerceAtLeast(1)
            MediaTarget(target.url, index, item.optString("id").takeIf(formatId::matches).orEmpty())
        } else target
        return sourceFrom(item, scoped, null)
    }

    private fun directSource(http: HttpInspection, url: String): MediaSource? {
        val file = http.direct ?: return null
        if (file.kind == MediaKind.IMAGE && InstagramPhoto.isInstagramDelivery(http.url)) {
            val info = InstagramPhoto.rendition(http.url)
            if (info.crop?.changesFrame(info.source) == true) {
                throw MediaException("Tautan ini berisi varian foto yang dipotong. Bagikan tautan postingan Instagram.")
            }
        }
        val title = http.title.ifBlank { hostOf(http.url) }
        val original = MediaChoice(
            file.kind, "File asli", details(file.extension.formatLabel(), sizeLabel(http.size)),
            url, file.extension
        )
        val choices = if (file.kind == MediaKind.IMAGE) listOf(original)
            else listOf(original) + conversions(url, "bestaudio/best")
        return MediaSource(title, hostOf(http.url), choices)
    }

    private fun collectionFrom(
        context: Context, info: JSONObject, root: MediaTarget, http: HttpInspection?
    ): MediaResult {
        val entries = info.optJSONArray("entries") ?: throw MediaException("Playlist ini kosong.")
        val items = mutableListOf<MediaItem>()
        val instagram = info.optString("extractor_key") == "Instagram"
        val parentUrl = httpLink(info.optString("webpage_url")) ?: root.url
        for (position in 0 until entries.length()) {
            ensureNotInterrupted()
            val entry = entries.optJSONObject(position) ?: continue
            val index = entry.optInt("playlist_index", position + 1).takeIf { it > 0 } ?: position + 1
            val entryId = entry.optString("id").takeIf(formatId::matches).orEmpty()
            val fallback = MediaTarget(root.url, index, entryId)
            val type = entry.optString("_type")
            val baseTitle = entry.optString("title").ifBlank { "Media $index" }
            val title = if (instagram) "$index - $baseTitle" else baseTitle
            val target = listOf("webpage_url", "original_url", "url").firstNotNullOfOrNull { key ->
                if (key == "url" && type !in setOf("url", "url_transparent")) null
                else httpLink(entry.optString(key))?.takeIf { it != root.url && it != parentUrl }
            }?.let(::MediaTarget) ?: fallback
            val unresolved = type in setOf("url", "url_transparent") || entry.has("entries")
            val source = if (unresolved) null else runCatching { sourceFrom(entry, target, null, instagram) }.getOrNull()
            if (!instagram || unresolved || source != null) items += MediaItem(title, target, source)
        }
        val generic = info.optString("extractor_key") == "Generic"
        if (generic && http != null) items.addAll(imageItems(http))
        if (items.isEmpty()) throw MediaException("Playlist ini kosong atau tidak memiliki media yang dapat diakses.")
        if (generic && items.size == 1 && entries.length() == 1) return inspectItem(context, items.single())
        val host = hostOf(http?.url ?: root.url)
        return MediaCollection(info.optString("title").ifBlank { http?.title ?: host }, host, items)
    }

    private fun imageItems(http: HttpInspection) = http.images.map {
        MediaItem(it.title, MediaTarget(it.choices.first().url), it)
    }

    private fun extract(context: Context, target: MediaTarget, listEntries: Boolean = false,
        fastPhotoShort: Boolean = false): JSONObject {
        initialize(context)
        ensureNotInterrupted()
        val request = request(target, listEntries, socketTimeout = if (fastPhotoShort) 5 else 12)
            .addOption("--dump-single-json").addOption("--skip-download")
        if (fastPhotoShort) {
            // A photo Short needs the player's audio formats. Use the full extractor if this client yields no audio.
            request.addOption("--extractor-args", "youtube:player_client=visionos;skip=hls,dash;player_skip=initial_data")
                .addOption("--extractor-retries", 0).addOption("--retries", 0)
        }
        if (listEntries) request.addOption("--flat-playlist").addOption("--ignore-errors")
        if (SocialGallery.instagramId(target.url) != null) request.addOption("--ignore-no-formats-error")
        val response = if (fastPhotoShort) {
            YoutubeDL.getInstance().execute(request, UUID.randomUUID().toString(), redirectErrorStream = false)
        } else {
            SiteCookies.withEngineFile(context, target.url) { cookies ->
                cookies?.let { request.addOption("--cookies", it.absolutePath) }
                YoutubeDL.getInstance().execute(request, UUID.randomUUID().toString(), redirectErrorStream = false)
            }
        }
        if (response.out.trim() == "null") throw IOException(response.err.ifBlank { "No media metadata" })
        return JSONObject(response.out.trim())
    }

    private fun ensureNotInterrupted(error: Throwable? = null) {
        if (Thread.currentThread().isInterrupted || error is InterruptedException) throw InterruptedException()
    }

    private fun sourceFrom(
        info: JSONObject, target: MediaTarget, http: HttpInspection?,
        instagram: Boolean = info.optString("extractor_key") == "Instagram"
    ): MediaSource {
        val url = target.url
        val title = info.optString("title").ifBlank { http?.title ?: hostOf(url) }
        val formats = info.optJSONArray("formats")
        val streams = if (formats == null) listOfNotNull(Stream.from(info))
        else (0 until formats.length()).mapNotNull { index -> formats.optJSONObject(index)?.let(Stream::from) }
        val video = streams.filter { it.video }.sortedWith(
            compareByDescending<Stream> { it.height }.thenByDescending { it.fps }.thenByDescending { it.bitrate }
        )
        val audio = streams.filter { !it.video && it.audio }.sortedByDescending { it.bitrate }
        val choices = mutableListOf<MediaChoice>()

        for (stream in video) {
            val compatible = when (stream.extension) {
                "mp4" -> audio.firstOrNull { it.extension == "m4a" || it.extension == "mp4" }
                "webm" -> audio.firstOrNull { it.extension == "webm" || it.extension == "opus" }
                else -> null
            }
            val companion = if (!stream.videoOnly) null else compatible ?: audio.firstOrNull()
            val format = if (companion != null && compatible == null) "mkv" else stream.extension
            val size = if (companion == null) stream.size
                else if (stream.size > 0 && companion.size > 0) stream.size + companion.size else -1
            val resolution = if (stream.height > 0) "${stream.height}p" else "Resolusi asli"
            val label = if (stream.fps > 35) "$resolution · ${stream.fps} fps" else resolution
            val silent = if (stream.videoOnly && companion == null) "Tanpa audio" else ""
            val selector = if (companion == null) stream.id else "${stream.id}+${companion.id}"
            val pixels = if (stream.width > 0 && stream.height > 0) "${stream.width} × ${stream.height}" else ""
            val description = details(format.formatLabel(), pixels, sizeLabel(size), silent)
            choices += MediaChoice(MediaKind.VIDEO, label, description, url, format, TransferMode.VIDEO, selector)
        }
        val uniqueVideo = choices.distinctBy { Triple(it.label, it.extension, it.detail.contains("Tanpa audio")) }
        choices.clear()
        choices.addAll(uniqueVideo)

        for (stream in audio.distinctBy { it.extension to it.bitrate.toInt() }.take(16)) {
            val rate = if (stream.bitrate > 0) "${stream.bitrate.toInt()} kbps" else ""
            val label = "Audio asli"
            choices += MediaChoice(
                MediaKind.AUDIO, label, details(stream.extension.formatLabel(), rate, sizeLabel(stream.size)),
                url, stream.extension, TransferMode.AUDIO, stream.id
            )
        }
        val bestAudio = audio.firstOrNull() ?: video.firstOrNull { !it.videoOnly }
        if (bestAudio != null) choices.addAll(conversions(url, bestAudio.id))
        if (choices.isEmpty() && instagram) choices.addAll(SocialGallery.instagramPhotos(info, url))
        if (choices.isEmpty()) {
            throw MediaException("Format yang tersedia tidak dapat diunduh.")
        }
        val scopedChoices = choices.map { choice ->
            if (choice.mode == TransferMode.DIRECT) choice
            else choice.copy(playlistIndex = target.playlistIndex, expectedId = target.expectedId)
        }
        return MediaSource(title, hostOf(url), scopedChoices)
    }

    private fun conversions(url: String, selector: String) = AlternateMedia.audioCodecs.keys.map { extension ->
        val quality = if (extension == "flac" || extension == "wav") "Konversi lossless" else "Konversi audio"
        MediaChoice(MediaKind.AUDIO, extension.formatLabel(), quality, url, extension, TransferMode.CONVERT_AUDIO, selector)
    }

    fun download(
        context: Context,
        item: DownloadEntry,
        directory: File,
        check: () -> Unit,
        progress: (Int) -> Unit
    ): File {
        val choice = item.choice
        if (choice.mode == TransferMode.DIRECT) return HttpTransfer(choice, directory, check, progress).download()
        if (choice.mode in setOf(TransferMode.HTTP_MUX, TransferMode.HTTP_AUDIO)) {
            return AlternateMedia.download(context, choice, directory, check, progress)
        }

        val selectedAlternate = AtomicFile(File(directory, "alternate.json"))
        val alternateDirectory = File(directory, "alternate")
        val saved = AlternateMedia.attempt(check) {
            MediaChoice.fromJson(JSONObject(selectedAlternate.readFully().decodeToString()))
        }
        if (saved != null) {
            AlternateMedia.attempt(check) {
                downloadAlternate(context, choice, saved, alternateDirectory, check, progress)
            }?.let { return it }
            selectedAlternate.delete()
        }
        try {
            return downloadWithYtDlp(context, choice, directory, check, progress)
        } catch (error: Exception) {
            check()
            if (error is InterruptedException || choice.playlistIndex > 0 || choice.expectedId.isNotEmpty() ||
                !canUseAlternate(error)) throw error
            val http = AlternateMedia.attempt(check) { HttpMedia.inspect(choice.url) }
            val sources = sequence {
                http?.let { directSource(it, choice.url) }?.let { yield(listOf(it)) }
                yieldAll(AlternateMedia.sources(context, choice.url, http, check))
            }
            for (group in sources) {
                check()
                val candidate = AlternateMedia.matching(group, choice) ?: continue
                val result = AlternateMedia.attempt(check) {
                    val stream = selectedAlternate.startWrite()
                    try {
                        stream.write(candidate.toJson().toString().encodeToByteArray())
                        selectedAlternate.finishWrite(stream)
                    } catch (error: Exception) {
                        selectedAlternate.failWrite(stream)
                        throw error
                    }
                    downloadAlternate(context, choice, candidate, alternateDirectory, check, progress)
                }
                if (result != null) return result
                selectedAlternate.delete()
            }
            throw error
        }
    }

    private fun downloadAlternate(
        context: Context, selected: MediaChoice, candidate: MediaChoice, directory: File,
        check: () -> Unit, progress: (Int) -> Unit
    ): File {
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Could not create alternate download folder")
        val output = AlternateMedia.download(context, candidate, directory, check, progress)
        AlternateMedia.verify(context, selected, output, check)
        return output
    }

    private fun downloadWithYtDlp(
        context: Context, choice: MediaChoice, directory: File, check: () -> Unit, progress: (Int) -> Unit
    ): File {
        initialize(context)
        check()
        val request = request(MediaTarget(choice.url, choice.playlistIndex, choice.expectedId))
            .addOption("--no-simulate")
            .addOption("--newline")
            .addOption("--progress")
            .addOption("--progress-delta", "0.5")
            .addOption("--progress-template", "download:dowku-progress:%(progress._percent_str)s")
            .addOption("--part")
            .addOption("--continue")
            .addOption("--concurrent-fragments", 3)
            .addOption("--abort-on-unavailable-fragments")
            .addOption("--retries", 3)
            .addOption("--fragment-retries", 3)
            .addOption("--format", choice.format)
            .addOption("--output", File(directory, "media.%(ext)s").absolutePath)

        when (choice.mode) {
            TransferMode.VIDEO -> request.addOption("--merge-output-format", choice.extension)
            TransferMode.CONVERT_AUDIO -> request.addOption("--extract-audio")
                .addOption("--audio-format", choice.extension).addOption("--audio-quality", "0")
            else -> Unit
        }

        SiteCookies.withEngineFile(context, choice.url) { cookies ->
            cookies?.let { request.addOption("--cookies", it.absolutePath) }
            YtDlpTransfer.execute(context, request, directory, check, progress)
        }
        check()
        return directory.listFiles()?.firstOrNull {
            it.isFile && it.name == "media.${choice.extension}" && it.length() > 0
        } ?: directory.listFiles()?.singleOrNull {
            it.isFile && it.nameWithoutExtension == "media" && extensionPattern.matches(it.extension) && it.length() > 0
        } ?: throw MediaException("Mesin unduhan tidak menghasilkan file yang dapat disimpan.")
    }

    internal fun canUseAlternate(error: Throwable?): Boolean {
        val text = error?.message.orEmpty().lowercase(Locale.ROOT)
        return error !is InterruptedException && listOf("drm", "no space left", "enospc").none(text::contains)
    }

    private fun drmOnly(info: JSONObject): Boolean {
        fun protected(format: JSONObject) = format.optBoolean("has_drm") || format.optString("has_drm") == "maybe"
        if (protected(info)) return true
        val formats = info.optJSONArray("formats") ?: return false
        val playable = (0 until formats.length()).mapNotNull(formats::optJSONObject)
            .filter { it.optString("ext") !in setOf("mhtml", "none") }
        return playable.isNotEmpty() && playable.all(::protected)
    }

    private fun request(target: MediaTarget, listEntries: Boolean = false, socketTimeout: Int = 12): YoutubeDLRequest {
        val url = httpLink(target.url) ?: throw MediaException("Tautan HTTP atau HTTPS tidak valid.")
        val request = YoutubeDLRequest(url)
            .addOption("--ignore-config").addOption("--no-warnings")
            .addOption("--socket-timeout", socketTimeout).addCommands(listOf("--"))
        if (listEntries || target.playlistIndex > 0) request.addOption("--yes-playlist")
        else request.addOption("--no-playlist")
        if (target.playlistIndex > 0) {
            request.addOption("--playlist-items", target.playlistIndex)
            if (formatId.matches(target.expectedId)) request.addOption("--match-filters", "id=${target.expectedId}")
        }
        return request
    }

    private data class Stream(
        val id: String, val extension: String, val width: Int, val height: Int, val fps: Int,
        val video: Boolean, val audio: Boolean, val videoOnly: Boolean, val bitrate: Double, val size: Long
    ) {
        companion object {
            fun from(data: JSONObject): Stream? {
                val id = data.optString("format_id")
                val extension = data.optString("ext")
                if (!formatId.matches(id) || !extensionPattern.matches(extension) ||
                    data.optBoolean("has_drm") || data.optString("has_drm") == "maybe" ||
                    extension in setOf("mhtml", "none")
                ) return null

                val videoCodec = if (data.isNull("vcodec")) "" else data.optString("vcodec")
                val audioCodec = if (data.isNull("acodec")) "" else data.optString("acodec")
                val width = data.optInt("width")
                val height = data.optInt("height")
                val media = mediaFile("", "file.$extension")
                val video = (videoCodec.isNotBlank() && videoCodec != "none") ||
                    (videoCodec.isBlank() && (height > 0 || media?.kind == MediaKind.VIDEO))
                val audio = (audioCodec.isNotBlank() && audioCodec != "none") ||
                    (audioCodec.isBlank() && media?.kind == MediaKind.AUDIO)
                if (!video && !audio) return null
                return Stream(id, extension, width, height, data.optDouble("fps", 0.0).toInt(),
                    video, audio, video && audioCodec == "none",
                    data.optDouble(if (!video) "abr" else "tbr", data.optDouble("tbr", 0.0)),
                    data.optLong("filesize", data.optLong("filesize_approx", -1)))
            }
        }
    }
}

fun details(vararg items: String): String = items.filter(String::isNotBlank).joinToString(" · ")

private fun sizeLabel(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.forLanguageTag("id"), "%.1f GB", bytes / 1073741824.0)
    bytes >= 1024 * 1024 -> String.format(Locale.forLanguageTag("id"), "%.1f MB", bytes / 1048576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

fun messageFor(error: Throwable?, inspecting: Boolean = false): String {
    if (error is MediaException) return error.message.orEmpty()
    val text = error?.message.orEmpty().lowercase(Locale.ROOT)
    return when {
        error is SocketTimeoutException || "timed out" in text -> "Koneksi terlalu lama. Periksa jaringan lalu coba lagi."
        "no space left" in text || "enospc" in text -> "Ruang penyimpanan tidak cukup."
        "http error 403" in text || "http error 401" in text || "sign in" in text ||
            "cookies" in text || "private" in text -> "Situs membatasi akses ke media ini. Coba tautan publik lain."
        "unsupported url" in text || "requested format" in text -> "Format ini tidak tersedia untuk tautan tersebut."
        "http error 404" in text || "http error 410" in text -> "Media tidak ditemukan atau tautan sudah kedaluwarsa."
        "http error 429" in text -> "Server membatasi permintaan. Coba lagi beberapa saat."
        "drm" in text -> "Media dilindungi DRM."
        "not initialized" in text || "cannot run program" in text || "permission denied" in text ->
            "Mesin unduhan tidak dapat dijalankan di perangkat ini."
        error is IOException -> "Transfer terputus atau file gagal disimpan. Coba lagi."
        inspecting -> "Tautan belum dapat dibaca. Periksa koneksi atau coba tautan media langsung."
        else -> "Unduhan gagal. Coba ulangi atau pilih format lain."
    }
}
