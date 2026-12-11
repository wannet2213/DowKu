package id.dowku

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class DownloadStatus(val label: String) {
    QUEUED("Dalam antrean"), DOWNLOADING("Mengunduh"), PAUSING("Menjeda"), PAUSED("Dijeda"),
    CANCELING("Membatalkan"), SAVING("Menyimpan"),
    COMPLETE("Selesai"), FAILED("Gagal"), CANCELED("Dibatalkan");

    val active get() = this == QUEUED || this == DOWNLOADING || this == PAUSING || this == CANCELING || this == SAVING
    val canPause get() = this == QUEUED || this == DOWNLOADING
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
    private val preferences = context.getSharedPreferences("downloads", Context.MODE_PRIVATE)
    private val staging = File(context.noBackupFilesDir, "transfers")
    private val handler = Handler(Looper.getMainLooper())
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
        if (entries.removeAll { it.id == id && !it.status.active }) {
            workDirectory(id).deleteRecursively()
            save()
            changed()
        }
    }

    fun observe(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun stopObserving(listener: () -> Unit) {
        listeners.remove(listener)
    }

    private fun save() {
        val json = JSONArray()
        for (entry in entries) json.put(entry.toJson())
        if (!preferences.edit().putString("entries", json.toString()).commit()) {
            android.util.Log.w("Dowku", "Download history could not be persisted")
        }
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
