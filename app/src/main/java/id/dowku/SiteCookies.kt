package id.dowku

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.google.common.net.InternetDomainName
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.net.URI

internal object SiteCookies {
    private const val MAX_IMPORT_BYTES = 512 * 1024
    private const val MAX_STORE_BYTES = 2 * 1024 * 1024
    private const val HEADER = "# Netscape HTTP Cookie File"
    private val cookieName = Regex("[A-Za-z0-9_!#$%&'*+.^`|~-]{1,128}")
    private val cookieValue = Regex("""[\x21\x23-\x2B\x2D-\x3A\x3C-\x5B\x5D-\x7E]{0,4096}""")
    private val cookiePath = Regex("""/[\x21-\x3A\x3C-\x7E]{0,511}""")
    private val dnsName = Regex("[a-z0-9.-]{1,253}")
    private val shortLinkSites = mapOf(
        "youtu.be" to "youtube.com",
        "fb.watch" to "facebook.com",
        "b23.tv" to "bilibili.com",
        "threads.net" to "threads.com"
    )

    @Volatile
    private var revision = 0L

    class Entry(
        val site: String,
        private val domain: String,
        private val includeSubdomains: Boolean,
        private val path: String,
        private val expires: Long,
        val name: String,
        private val value: String,
        private val httpOnly: Boolean
    ) {
        val origin = "https://$domain/"
        val key = Triple(domain, path, name)
        val active: Boolean get() = expires == 0L || expires > System.currentTimeMillis() / 1000
        val record: String get() = listOf(
            (if (httpOnly) "#HttpOnly_" else "") + (if (includeSubdomains) "." else "") + domain,
            if (includeSubdomains) "TRUE" else "FALSE", path, "TRUE", expires.toString(), name, value
        ).joinToString("\t")

        fun browserCookie(): String = buildString {
            append(name).append('=').append(value).append("; Path=").append(path)
            if (includeSubdomains) append("; Domain=").append(domain)
            append("; Secure")
            if (httpOnly || name == "sessionid") append("; HttpOnly")
        }
    }

    class Session(val entries: List<Entry>, private val version: Long) {
        val isCurrent: Boolean get() = version == revision
    }

    data class Site(val domain: String, val active: Boolean)

    fun secureHost(url: String): String? = runCatching {
        val uri = URI(url)
        uri.host?.lowercase()?.takeIf {
            uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null && uri.port in setOf(-1, 443)
        }
    }.getOrNull()

    private fun siteOf(host: String): String? {
        if (!dnsName.matches(host) || host.endsWith('.') || ".." in host) return null
        return runCatching { InternetDomainName.from(host).topPrivateDomain().toString() }.getOrNull()
    }

    fun importFiles(context: Context, uris: List<Uri>) {
        val pending = linkedMapOf<Triple<String, String, String>, Entry>()
        var size = HEADER.length + 2
        for (uri in uris) {
            val contents = context.contentResolver.openInputStream(uri)?.use { readLimited(it, MAX_IMPORT_BYTES) }
                ?: throw MediaException("File cookies.txt tidak bisa dibuka.")
            val entries = parse(contents).filter { it.active }
            if (entries.isEmpty()) throw MediaException("File tidak berisi cookie situs yang masih berlaku.")
            for (entry in entries) {
                val previous = pending.put(entry.key, entry)
                size += entry.record.length + 1 - (previous?.let { it.record.length + 1 } ?: 0)
                if (size > MAX_STORE_BYTES) throw MediaException("Total cookie yang diimpor melebihi 2 MB.")
            }
        }
        if (pending.isEmpty()) return
        synchronized(this) {
            val merged = read(context).filter { it.active }.associateByTo(linkedMapOf()) { it.key }
            merged.putAll(pending)
            write(context, merged.values)
        }
        SiteWebSession.sessionChanged()
    }

    fun remove(context: Context, site: String) {
        synchronized(this) {
            write(context, read(context).filterNot { it.site == site })
        }
        SiteWebSession.sessionChanged()
    }

    @Synchronized
    fun sites(context: Context): List<Site> = read(context).groupBy { it.site }
        .map { (site, entries) -> Site(site, entries.any { it.active }) }.sortedBy { it.domain }

    @Synchronized
    fun session(context: Context, url: String): Session? {
        val host = secureHost(url) ?: return null
        val site = siteOf(host) ?: return null
        val alias = shortLinkSites[site]?.takeIf { host == site || host == "www.$site" }
        val entries = runCatching { read(context) }.getOrDefault(emptyList())
            .filter { it.active && (it.site == site || it.site == alias) }
        return entries.takeIf { it.isNotEmpty() }?.let { Session(it, revision) }
    }

    fun <T> withEngineFile(context: Context, url: String, run: (File?) -> T): T {
        val session = session(context, url) ?: return run(null)
        val scratch = File.createTempFile("site-session-", ".txt", context.cacheDir)
        return try {
            scratch.writeBytes(encode(session.entries))
            run(scratch)
        } finally {
            scratch.delete()
        }
    }

    private fun read(context: Context): List<Entry> {
        val file = AtomicFile(File(context.noBackupFilesDir, "site-cookies.txt"))
        return try {
            file.openRead().use { parse(readLimited(it, MAX_STORE_BYTES)) }
        } catch (_: FileNotFoundException) {
            try {
                legacyFile(context).openRead().use { parse(readLimited(it, MAX_IMPORT_BYTES)) }
                    .filter { it.site == "threads.com" || it.site == "threads.net" }
            } catch (_: FileNotFoundException) {
                emptyList()
            }
        }
    }

    private fun legacyFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "threads-cookies.txt"))

    private fun write(context: Context, entries: Collection<Entry>) {
        val bytes = encode(entries)
        if (bytes.size > MAX_STORE_BYTES) throw MediaException("Total cookie tersimpan melebihi 2 MB.")
        val file = AtomicFile(File(context.noBackupFilesDir, "site-cookies.txt"))
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
        revision++
        legacyFile(context).delete()
    }

    private fun encode(entries: Collection<Entry>) =
        entries.joinToString("\n", "$HEADER\n", "\n") { it.record }.encodeToByteArray()

    private fun readLimited(input: InputStream, limit: Int): String {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit + 1 - bytes.size()))
            if (read <= 0) break
            if (bytes.size() + read > limit) throw MediaException("File cookie melebihi batas ukuran.")
            bytes.write(buffer, 0, read)
        }
        return bytes.toString(Charsets.UTF_8.name())
    }

    private fun parse(text: String): List<Entry> {
        val lines = text.removePrefix("\uFEFF").lineSequence().iterator()
        if (!lines.hasNext() || lines.next().trim() !in setOf(HEADER, "# HTTP Cookie File")) {
            throw MediaException("Pilih file cookies.txt dengan format Netscape.")
        }
        return lines.asSequence().mapNotNull { line ->
            val httpOnly = line.startsWith("#HttpOnly_")
            val record = line.removePrefix("#HttpOnly_")
            if (record.isBlank() || record.startsWith('#')) return@mapNotNull null
            val fields = record.split('\t', limit = 7)
            if (fields.size != 7) return@mapNotNull null
            val (domainField, scope, path, secure, expiration) = fields
            if (scope !in setOf("TRUE", "FALSE") || secure !in setOf("TRUE", "FALSE") ||
                !cookiePath.matches(path) || !cookieName.matches(fields[5]) ||
                !cookieValue.matches(fields[6])) return@mapNotNull null
            val domain = domainField.removePrefix(".").lowercase()
            val site = siteOf(domain) ?: return@mapNotNull null
            val expires = if (expiration.isEmpty()) 0L else expiration.toLongOrNull()?.takeIf { it >= 0 }
                ?: return@mapNotNull null
            Entry(site, domain, scope == "TRUE", path, expires, fields[5], fields[6], httpOnly)
        }.toList()
    }
}
