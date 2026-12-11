package id.dowku

import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

internal object InstagramPhoto {
    private val cropToken = Regex("""c(\d+)\.(\d+)\.(\d+)\.(\d+)[a-z]?""")
    private val resizeToken = Regex("""[sp](\d{1,5})x(\d{1,5})""")
    private val encodedSize = Regex("""(?:^|\.)image_urlgen\.(\d{1,5})x(\d{1,5})(?:\.|$)""")

    data class Size(val width: Int, val height: Int) {
        val area get() = width.toLong() * height
        fun matches(other: Size): Boolean =
            abs(width.toDouble() * other.height / (height.toDouble() * other.width) - 1.0) < .035

        companion object {
            fun from(width: Int, height: Int) = if (width > 0 && height > 0) Size(width, height) else null
        }
    }

    data class Crop(val x: Int, val y: Int, val size: Size) {
        fun changesFrame(source: Size?) = x != 0 || y != 0 || size != source
    }

    data class Rendition(val crop: Crop? = null, val resize: Size? = null, val source: Size? = null)

    fun isInstagramDelivery(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase().orEmpty()
        return host.endsWith(".cdninstagram.com") ||
            (host.startsWith("instagram.") && host.endsWith(".fbcdn.net"))
    }

    fun rendition(url: String): Rendition {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return Rendition()
        if (host != "cdninstagram.com" && !host.endsWith(".cdninstagram.com") &&
            host != "fbcdn.net" && !host.endsWith(".fbcdn.net")) return Rendition()
        val tokens = uri.getQueryParameter("stp").orEmpty().split('_') + uri.pathSegments
        val crop = tokens.firstNotNullOfOrNull { token ->
            val parts = cropToken.matchEntire(token)?.groupValues ?: return@firstNotNullOfOrNull null
            val frame = size(parts, 3) ?: return@firstNotNullOfOrNull null
            Crop(parts[1].toIntOrNull() ?: return@firstNotNullOfOrNull null,
                parts[2].toIntOrNull() ?: return@firstNotNullOfOrNull null, frame)
        }
        val resize = tokens.firstNotNullOfOrNull { resizeToken.matchEntire(it)?.groupValues?.let { bits -> size(bits, 1) } }
        val source = uri.getQueryParameter("efg")?.takeIf { it.length <= 2048 }?.let { encoded ->
            runCatching {
                val tag = JSONObject(Base64.decode(encoded, Base64.URL_SAFE).decodeToString()).optString("vencode_tag")
                encodedSize.find(tag)?.groupValues?.let { size(it, 1) }
            }.getOrNull()
        }
        return Rendition(crop, resize, source)
    }

    private fun size(parts: List<String>, offset: Int) =
        Size.from(parts[offset].toIntOrNull() ?: 0, parts[offset + 1].toIntOrNull() ?: 0)

    fun verify(file: File, source: Size) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val actual = Size.from(bounds.outWidth, bounds.outHeight)
        if (actual != null) {
            if (actual.matches(source)) return
            val orientation = runCatching {
                ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val rotated = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
            if (rotated && Size(actual.height, actual.width).matches(source)) return
        }
        throw MediaException("File foto tidak sesuai dengan rasio sumber Instagram.")
    }
}
