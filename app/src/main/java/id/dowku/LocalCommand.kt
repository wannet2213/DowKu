package id.dowku

import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

internal object LocalCommand {
    fun run(builder: ProcessBuilder, check: () -> Unit, timeoutMs: Long? = null): String {
        check()
        val process = builder.redirectErrorStream(true).start()
        val output = ByteArrayOutputStream()
        val reader = Thread({
            runCatching {
                process.inputStream.use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (total + count <= 2 * 1024 * 1024) {
                            output.write(buffer, 0, count)
                            total += count
                        }
                    }
                }
            }
        }, "Dowku local tool output")
        reader.start()
        process.outputStream.close()
        val start = SystemClock.elapsedRealtime()
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                check()
                if (timeoutMs != null && SystemClock.elapsedRealtime() - start >= timeoutMs) {
                    throw IOException("Local tool timed out")
                }
            }
            reader.join()
            check()
            if (process.exitValue() != 0) throw IOException("Local media tool failed")
            return output.toByteArray().decodeToString()
        } finally {
            if (process.isAlive) {
                val interrupted = Thread.interrupted()
                try {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                } finally {
                    if (interrupted) Thread.currentThread().interrupt()
                }
            }
        }
    }
}
