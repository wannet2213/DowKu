package id.dowku

import android.content.Context
import android.util.AtomicFile
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object YtDlpTransfer {
    private val progressLine = Regex("""dowku-progress:\s*(\d+(?:\.\d+)?)%""")

    @Suppress("DEPRECATION")
    fun installBundledEngine(context: Context) {
        val preferences = context.getSharedPreferences("yt-dlp", Context.MODE_PRIVATE)
        val updatedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val path = archivePath(context)
        if (path.isFile && preferences.getLong("package_updated_at", -1) == updatedAt) return

        // The wrapper reuses the installed archive even after the APK bundles a new engine.
        val archive = AtomicFile(path)
        val output = archive.startWrite()
        try {
            context.resources.openRawResource(R.raw.ytdlp).use { it.copyTo(output) }
            archive.finishWrite(output)
        } catch (error: Exception) {
            archive.failWrite(output)
            throw error
        }
        preferences.edit().putLong("package_updated_at", updatedAt).apply()
    }

    private fun archivePath(context: Context): File =
        File(context.noBackupFilesDir, "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}")

    fun execute(
        context: Context,
        request: YoutubeDLRequest,
        directory: File,
        check: () -> Unit,
        progress: (Int) -> Unit
    ) {
        // The Android wrapper initializes these bundled runtimes. Downloads own their
        // process so requesting a pause can interrupt yt-dlp and its FFmpeg children.
        val base = File(context.noBackupFilesDir, YoutubeDL.baseName)
        val packages = File(base, "packages")
        val python = File(packages, "python/usr")
        val ffmpeg = File(packages, "ffmpeg/usr/lib")
        val archive = archivePath(context)
        val native = File(context.applicationInfo.nativeLibraryDir)
        val command = listOf(
            File(native, "libpython.so").absolutePath, "-c", bootstrap, archive.absolutePath,
            "--no-cache-dir", "--js-runtimes", "quickjs:${File(native, "libqjs.so").absolutePath}",
            "--ffmpeg-location", File(native, "libffmpeg.so").absolutePath
        ) + request.buildCommand()
        check()
        val process = ProcessBuilder(command).directory(directory).redirectErrorStream(true).apply {
            environment().apply {
                this["LD_LIBRARY_PATH"] = "${File(python, "lib").absolutePath}:${ffmpeg.absolutePath}"
                this["SSL_CERT_FILE"] = File(python, "etc/tls/cert.pem").absolutePath
                this["PATH"] = "${this["PATH"].orEmpty()}:${native.absolutePath}"
                this["PYTHONHOME"] = python.absolutePath
                this["HOME"] = python.absolutePath
                this["TMPDIR"] = context.cacheDir.absolutePath
            }
        }.start()

        var lastError = ""
        val reader = Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val percent = progressLine.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                        if (percent != null) progress((percent * 0.9).toInt().coerceIn(0, 90))
                        if ("ERROR:" in line || "Traceback" in line) lastError = line.take(2_000)
                    }
                }
            } catch (_: IOException) {
                // The process can close its pipe when stopped.
            }
        }, "Dowku yt-dlp output")
        reader.start()
        try {
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) check()
            reader.join()
            check()
            if (process.exitValue() != 0) throw IOException(lastError.ifBlank { "yt-dlp exited with an error" })
        } catch (error: InterruptedException) {
            stop(process, reader)
            throw error
        } finally {
            runCatching { process.outputStream.close() }
        }
    }

    private fun stop(process: Process, reader: Thread) {
        Thread.interrupted()
        try {
            runCatching {
                if (process.isAlive) {
                    process.outputStream.write(1)
                    process.outputStream.flush()
                }
            }
            if (!process.waitFor(23, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor()
            }
            reader.join(1_000)
        } finally {
            Thread.currentThread().interrupt()
        }
    }

    private val bootstrap = """
        import os
        import signal
        import sys
        import threading
        import time

        os.setsid()
        archive = sys.argv.pop(1)
        sys.argv[0] = archive
        sys.path.insert(0, archive)

        def stop_on_request():
            if os.read(0, 1):
                os.killpg(0, signal.SIGINT)
                time.sleep(20)
                os.killpg(0, signal.SIGKILL)

        threading.Thread(target=stop_on_request, daemon=True).start()
        from yt_dlp import main
        main()
    """.trimIndent()
}
