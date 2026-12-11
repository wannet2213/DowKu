package id.dowku

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: DownloadStore
    private val running = linkedMapOf<String, Transfer>()
    private var foreground = false
    private var lastStartId = 0
    private var stopping = false
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        store = DownloadStore.open(this)
        notifications.createNotificationChannels(listOf(
            NotificationChannel(PROGRESS_CHANNEL, "Progres unduhan", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(COMPLETE_CHANNEL, "Unduhan selesai", NotificationManager.IMPORTANCE_DEFAULT)
        ))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val action = intent?.action
        if (action == ACTION_PAUSE || action == ACTION_CANCEL) {
            controlTransfer(intent.getStringExtra(EXTRA_ID).orEmpty(), action == ACTION_PAUSE)
        } else if (!foreground && !stopping) {
            try {
                startForeground(PROGRESS_NOTIFICATION_ID, progressNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                foreground = true
            } catch (_: IllegalStateException) {
                halt("Android tidak dapat memulai unduhan di latar belakang.")
            }
        }
        next()
        return START_NOT_STICKY
    }

    private fun controlTransfer(id: String, pause: Boolean) {
        val entry = store.get(id) ?: return
        val transfer = running[id]
        if (transfer != null && entry.status == DownloadStatus.DOWNLOADING) {
            transfer.stop(if (pause) DownloadStatus.PAUSED else DownloadStatus.CANCELED)
        } else if (entry.status == DownloadStatus.QUEUED || (!pause && entry.status == DownloadStatus.PAUSED)) {
            val status = if (pause) DownloadStatus.PAUSED else DownloadStatus.CANCELED
            store.update(id) { it.copy(status = status, progress = if (pause) it.progress else -1, message = "") }
            if (!pause) store.workDirectory(id).deleteRecursively()
        }
    }

    private fun next() {
        if (stopping) return
        if (foreground) {
            val available = MAX_TRANSFERS - running.size
            if (available > 0) {
                val waiting = store.snapshot().asReversed().asSequence()
                    .filter { it.status == DownloadStatus.QUEUED && it.id !in running }
                for (entry in waiting.take(available)) {
                    val transfer = Transfer(entry)
                    running[entry.id] = transfer
                    store.update(entry.id) { it.copy(status = DownloadStatus.DOWNLOADING, progress = -1) }
                    transfer.thread.start()
                }
            }
            if (running.isNotEmpty()) {
                refreshNotification()
                return
            }
            foreground = false
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf(lastStartId)
    }

    private data class StopRequest(val status: DownloadStatus, val message: String)

    private inner class Transfer(val entry: DownloadEntry) {
        @Volatile private var stopRequest: StopRequest? = null
        private val lastUpdate = AtomicLong()
        val thread = Thread(::run, "Dowku transfer")

        @Synchronized
        fun stop(status: DownloadStatus, message: String = "") {
            if (store.get(entry.id)?.status != DownloadStatus.DOWNLOADING) return
            stopRequest = StopRequest(status, message)
            val stoppingStatus = if (status == DownloadStatus.CANCELED) DownloadStatus.CANCELING else DownloadStatus.PAUSING
            store.update(entry.id) { it.copy(status = stoppingStatus) }
            thread.interrupt()
        }

        private fun check() {
            if (stopRequest != null || Thread.currentThread().isInterrupted) throw InterruptedException()
        }

        private fun progress(percent: Int) {
            val now = SystemClock.elapsedRealtime()
            val previous = lastUpdate.get()
            if (now - previous < 450 || !lastUpdate.compareAndSet(previous, now)) return
            store.update(entry.id, persist = false) {
                if (it.status == DownloadStatus.DOWNLOADING) it.copy(progress = maxOf(it.progress, percent)) else it
            }
            main.post { refreshNotification() }
        }

        private fun run() {
            val directory = store.workDirectory(entry.id)
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Dowku:Transfer")
            var finalStatus = DownloadStatus.FAILED
            try {
                wake.acquire(6 * 60 * 60 * 1000L)
                if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Could not create download folder")
                val choice = MediaEngine.resolveChoice(this@DownloadService, entry.choice)
                check()
                if (choice != entry.choice) store.update(entry.id) { it.copy(choice = choice) }
                val output = MediaEngine.download(
                    this@DownloadService, entry.copy(choice = choice), directory, ::check, ::progress
                )
                val filename = saveToDownloads(output, choice)
                finalStatus = DownloadStatus.COMPLETE
                main.post { notifyCompleted(entry.id, filename) }
            } catch (error: Exception) {
                finalStatus = settleFailure(error)
            } finally {
                if (wake.isHeld) wake.release()
                if (finalStatus == DownloadStatus.COMPLETE || finalStatus == DownloadStatus.CANCELED) directory.deleteRecursively()
                main.post {
                    running.remove(entry.id)
                    next()
                }
            }
        }

        @Synchronized
        private fun settleFailure(error: Exception): DownloadStatus {
            Thread.interrupted()
            val stop = stopRequest
            val status = stop?.status ?: DownloadStatus.FAILED
            store.update(entry.id) {
                it.copy(
                    status = status, progress = if (status == DownloadStatus.CANCELED) -1 else it.progress,
                    uri = "", filename = "", mime = "", message = stop?.message ?: messageFor(error)
                )
            }
            return status
        }

        @Synchronized
        private fun beginSaving(choice: MediaChoice) {
            check()
            store.update(entry.id) { it.copy(status = DownloadStatus.SAVING, progress = 95, choice = choice) }
        }

        private fun saveToDownloads(file: File, choice: MediaChoice): String {
            val filename = safeFileName(entry.title, file.extension)
            val mime = mimeFor(file.extension, choice.kind)
            val folder = when (mime.substringBefore('/')) {
                "video" -> "Video"
                "image" -> "Gambar"
                "audio" -> "Audio"
                else -> "Lainnya"
            }
            beginSaving(choice)
            main.post { refreshNotification() }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Dowku/$folder")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Could not reserve download")

            try {
                store.update(entry.id) { it.copy(uri = uri.toString(), filename = filename, mime = mime) }
                val size = resolver.openOutputStream(uri)?.use { target -> file.inputStream().use { it.copyTo(target) } }
                if (size != file.length()) throw IOException("Download was not written completely")
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                if (resolver.update(uri, values, null, null) != 1) throw IOException("Could not publish download")
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw error
            }

            val actualName = runCatching {
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            }.getOrNull() ?: filename
            store.update(entry.id) {
                it.copy(status = DownloadStatus.COMPLETE, progress = 100, filename = actualName)
            }
            return actualName
        }
    }

    private fun refreshNotification() {
        if (foreground && !stopping && running.isNotEmpty()) {
            notifications.notify(PROGRESS_NOTIFICATION_ID, progressNotification())
        }
    }

    private fun openDownloads(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).putExtra(EXTRA_SHOW_DOWNLOADS, true)
        return PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun notifyCompleted(id: String, filename: String) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        if (!notifications.areNotificationsEnabled()) return
        val completed = Notification.Builder(this, COMPLETE_CHANNEL)
            .setSmallIcon(R.drawable.ic_status_download_complete)
            .setContentTitle("Unduhan selesai")
            .setContentText(filename)
            .setStyle(Notification.BigTextStyle().bigText(filename))
            .setContentIntent(openDownloads())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        notifications.notify(id, COMPLETE_NOTIFICATION_ID, completed)
    }

    private fun progressNotification(): Notification {
        val active = running.keys.mapNotNull(store::get).filter { it.status.active }
        val entry = active.singleOrNull()
        val progress = if (active.isEmpty() || active.any { it.progress < 0 }) -1 else active.map { it.progress }.average().toInt()
        val title = when {
            entry != null -> entry.title
            active.size > 1 -> "${active.size} unduhan aktif"
            else -> "Antrean unduhan"
        }
        val status = when {
            entry?.status == DownloadStatus.DOWNLOADING && progress >= 0 -> "Mengunduh · $progress%"
            entry != null -> entry.status.label
            progress >= 0 -> "$progress%"
            else -> "Ketuk untuk melihat unduhan"
        }
        val builder = Notification.Builder(this, PROGRESS_CHANNEL)
            .setSmallIcon(R.drawable.ic_status_download)
            .setContentTitle(title)
            .setContentText(status)
            .setProgress(100, progress.coerceAtLeast(0), progress < 0)
            .setContentIntent(openDownloads())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)

        if (entry != null && entry.status == DownloadStatus.DOWNLOADING) {
            for ((action, label) in listOf(ACTION_PAUSE to "Jeda", ACTION_CANCEL to "Batalkan")) {
                val intent = Intent(this, DownloadService::class.java).setAction(action).putExtra(EXTRA_ID, entry.id)
                val pending = PendingIntent.getService(
                    this, entry.id.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(Notification.Action.Builder(null, label, pending).build())
            }
        }
        return builder.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        halt("Waktu unduhan di latar belakang habis.")
    }

    private fun halt(reason: String) {
        stopping = true
        running.values.forEach { it.stop(DownloadStatus.PAUSED, reason) }
        foreground = false
        store.failQueued(reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running.isNotEmpty() && !stopping) halt("Unduhan dihentikan oleh Android.")
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SHOW_DOWNLOADS = "id.dowku.SHOW_DOWNLOADS"
        private const val MAX_TRANSFERS = 2
        private const val ACTION_PAUSE = "id.dowku.PAUSE"
        private const val ACTION_CANCEL = "id.dowku.CANCEL"
        private const val EXTRA_ID = "id.dowku.DOWNLOAD_ID"
        private const val PROGRESS_CHANNEL = "transfers"
        private const val COMPLETE_CHANNEL = "downloads_completed"
        private const val PROGRESS_NOTIFICATION_ID = 110
        private const val COMPLETE_NOTIFICATION_ID = 111

        fun start(context: Context) {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        }

        fun pause(context: Context, id: String) = control(context, id, ACTION_PAUSE)

        fun cancel(context: Context, id: String) = control(context, id, ACTION_CANCEL)

        private fun control(context: Context, id: String, action: String) {
            context.startService(Intent(context, DownloadService::class.java).setAction(action).putExtra(EXTRA_ID, id))
        }
    }
}
