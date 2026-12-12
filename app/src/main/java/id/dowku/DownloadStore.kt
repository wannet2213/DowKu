package id.dowku

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors

enum class DownloadStatus(val label: String) {
    QUEUED("Dalam antrean"), DOWNLOADING("Mengunduh"), PAUSING("Menjeda"), PAUSED("Dijeda"),
    CANCELING("Membatalkan"), SAVING("Menyimpan"),
    COMPLETE("Selesai"), FAILED("Gagal"), CANCELED("Dibatalkan");

    val active get() = this == QUEUED || this == DOWNLOADING || this == PAUSING || this == CANCELING || this == SAVING
    val canPause get() = this == QUEUED || this == DOWNLOADING
    val inHistory get() = this == COMPLETE || this == FAILED || this == CANCELED
}

data class DownloadEntry(
    val id: String,
    val title: String,
    val choice: MediaChoice,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val progress: Int = -1,
    val uri: String = "",
    val filename: String = "",
    val mime: String = "",
    val message: String = ""
) {
    val hasDownloadUri get() = status == DownloadStatus.COMPLETE && uri.isNotBlank()

    fun toJson() = JSONObject().put("id", id).put("title", title).put("choice", choice.toJson())
        .put("status", status.name).put("uri", uri).put("filename", filename)
        .put("mime", mime).put("message", message).put("progress", progress)

    companion object {
        fun fromJson(json: JSONObject) = DownloadEntry(
            json.getString("id"), json.getString("title"), MediaChoice.fromJson(json.getJSONObject("choice")),
            DownloadStatus.valueOf(json.getString("status")), progress = json.optInt("progress", -1),
            uri = json.optString("uri"), filename = json.optString("filename"),
            mime = json.optString("mime"), message = json.optString("message")
        )
    }
}

class DownloadStore private constructor(context: Context) {
    internal data class HistoryRemoval(val removed: Int, val fileFailures: Int)

    private val preferences = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val owner = context.packageName
    private val staging = File(context.noBackupFilesDir, "transfers")
    private val handler = Handler(Looper.getMainLooper())
    private val removalWorker = Executors.newSingleThreadExecutor()
    private val listeners = linkedSetOf<() -> Unit>()
    private val entries = mutableListOf<DownloadEntry>()
    private val notifyListeners = Runnable { listeners.toList().forEach { it() } }

    init {
        val saved = runCatching { JSONArray(preferences.getString("entries", "[]")) }.getOrDefault(JSONArray())
        for (index in 0 until saved.length()) {
            val entry = runCatching { DownloadEntry.fromJson(saved.getJSONObject(index)) }.getOrNull() ?: continue
            entries += when {
                !entry.status.active -> entry
                entry.uri.isNotEmpty() && wasPublished(context, Uri.parse(entry.uri)) -> entry.copy(status = DownloadStatus.COMPLETE)
                entry.status == DownloadStatus.CANCELING -> entry.copy(status = DownloadStatus.CANCELED, progress = -1)
                entry.status == DownloadStatus.PAUSING -> entry.copy(status = DownloadStatus.PAUSED)
                else -> entry.copy(
                    status = DownloadStatus.FAILED, uri = "", filename = "", mime = "",
                    message = "Unduhan terhenti saat aplikasi ditutup."
                )
            }
        }
        save()
        File(context.cacheDir, "transfers").deleteRecursively()
        val retained = entries.filter { it.status == DownloadStatus.PAUSED || it.status == DownloadStatus.FAILED }
            .map { it.id }.toSet()
        staging.listFiles()?.filterNot { it.name in retained }?.forEach { it.deleteRecursively() }
    }

    fun workDirectory(id: String): File = File(staging, UUID.fromString(id).toString())

    private fun wasPublished(context: Context, uri: Uri): Boolean = runCatching {
        val resolver = context.contentResolver
        val pending = resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use {
            if (it.moveToFirst()) it.getInt(0) == 1 else null
        }
        if (pending == true) resolver.delete(uri, null, null)
        pending == false
    }.getOrDefault(false)

    @Synchronized
    fun snapshot(): List<DownloadEntry> = entries.toList()

    @Synchronized
    fun get(id: String): DownloadEntry? = entries.firstOrNull { it.id == id }

    @Synchronized
    fun enqueue(items: List<Pair<String, MediaChoice>>): List<DownloadEntry> {
        val batch = items.map { (title, choice) -> DownloadEntry(UUID.randomUUID().toString(), title, choice) }
        entries.addAll(0, batch.asReversed())
        save()
        changed()
        return batch
    }

    @Synchronized
    fun failQueued(message: String, ids: Set<String>? = null) {
        var modified = false
        for (index in entries.indices) {
            val entry = entries[index]
            if (entry.status != DownloadStatus.QUEUED || (ids != null && entry.id !in ids)) continue
            entries[index] = entry.copy(status = DownloadStatus.FAILED, message = message)
            modified = true
        }
        if (modified) {
            save()
            changed()
        }
    }

    @Synchronized
    fun update(id: String, persist: Boolean = true, transform: (DownloadEntry) -> DownloadEntry) {
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) return
        val result = transform(entries[index])
        if (result == entries[index]) return
        entries[index] = result
        if (persist) save()
        changed()
    }

    @Synchronized
    fun remove(id: String) {
        removeEntries { it.id == id && !it.status.active }
    }

    internal fun removeHistory(ids: Set<String>, deleteFiles: Boolean, onComplete: (HistoryRemoval?) -> Unit) {
        removalWorker.execute {
            val failures = mutableSetOf<String>()
            if (deleteFiles) {
                for (entry in snapshot()) {
                    if (entry.id in ids && entry.hasDownloadUri && !deleteSavedFile(Uri.parse(entry.uri))) {
                        failures.add(entry.id)
                    }
                }
            }
            val removed = removeHistoryRecords(ids - failures)
            handler.post { onComplete(removed?.let { HistoryRemoval(it, failures.size) }) }
        }
    }

    private fun deleteSavedFile(uri: Uri): Boolean {
        val path = uri.pathSegments
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != MediaStore.AUTHORITY ||
            uri.query != null || uri.fragment != null || path.size != 3 || path[1] != "downloads" ||
            (path[2].toLongOrNull() ?: 0) <= 0
        ) return false

        return runCatching {
            val deleted = resolver.delete(uri, "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?", arrayOf(owner))
            // A missing row can mean the file was deleted before the history was saved.
            deleted > 0 || resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)
                ?.use { !it.moveToFirst() } == true
        }.getOrDefault(false)
    }

    @Synchronized
    private fun removeHistoryRecords(ids: Set<String>): Int? =
        removeEntries { it.id in ids && it.status.inHistory }

    private fun removeEntries(matches: (DownloadEntry) -> Boolean): Int? {
        val removed = entries.filter(matches)
        if (removed.isEmpty()) return 0
        val ids = removed.mapTo(hashSetOf()) { it.id }
        val remaining = entries.filterNot { it.id in ids }
        if (!save(remaining)) return null
        entries.clear()
        entries.addAll(remaining)
        for (id in ids) workDirectory(id).deleteRecursively()
        changed()
        return removed.size
    }

    fun observe(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun stopObserving(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun save(snapshot: List<DownloadEntry> = entries): Boolean {
        val json = JSONArray()
        for (entry in snapshot) json.put(entry.toJson())
        val saved = preferences.edit().putString("entries", json.toString()).commit()
        if (!saved) {
            android.util.Log.w("Dowku", "Download history could not be persisted")
        }
        return saved
    }

    private fun changed() {
        handler.removeCallbacks(notifyListeners)
        handler.post(notifyListeners)
    }

    companion object {
        private var instance: DownloadStore? = null

        @Synchronized
        fun open(context: Context): DownloadStore = instance
            ?: DownloadStore(context.applicationContext).also { instance = it }
    }
}
