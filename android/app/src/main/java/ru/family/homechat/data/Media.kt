package ru.family.homechat.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.IOException
import java.util.UUID

const val MAX_FILE_BYTES = 50L * 1024 * 1024

/** Something picked or shared, not yet sent. */
data class Attachment(val uri: Uri, val name: String, val mime: String, val size: Long) {
    val isImage get() = mime.startsWith("image/")
    val isVideo get() = mime.startsWith("video/")
}

class TooLargeException : Exception()

object Media {
    data class Prepared(val file: File, val name: String, val mime: String, val type: String,
                        val width: Int = 0, val height: Int = 0, val thumb: File? = null)

    fun describe(ctx: Context, uri: Uri, fallbackMime: String? = null): Attachment {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = -1L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        val mime = ctx.contentResolver.getType(uri) ?: fallbackMime ?: "application/octet-stream"
        return Attachment(uri, name, mime, size)
    }

    fun prepare(ctx: Context, a: Attachment, dir: File): Prepared {
        return when {
            a.isImage && a.mime != "image/gif" -> compressImage(ctx, a, dir)
            a.isVideo -> {
                val f = copy(ctx, a, dir)
                videoInfo(f, dir, a)
            }
            else -> {
                val f = copy(ctx, a, dir)
                Prepared(f, a.name, a.mime, if (a.isImage) "image" else "file")
            }
        }
    }

    private fun copy(ctx: Context, a: Attachment, dir: File): File {
        val out = File(dir, UUID.randomUUID().toString())
        val stream = ctx.contentResolver.openInputStream(a.uri) ?: throw IOException("Attachment is unreadable")
        stream.use { input ->
            out.outputStream().use { output ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_FILE_BYTES) { out.delete(); throw TooLargeException() }
                    output.write(buf, 0, n)
                }
            }
        }
        return out
    }

    /** A full-size WebP and a separate thumbnail for the image gallery. */
    private fun compressImage(ctx: Context, a: Attachment, dir: File): Prepared {
        // Not decodable (heic on old phones, etc.) — send as is.
        val bmp = decode(ctx, a.uri, 1920) ?: return Prepared(copy(ctx, a, dir), a.name, a.mime, "file")
        val out = File(dir, UUID.randomUUID().toString())
        try {
            out.outputStream().use {
                if (!bmp.compress(WEBP, WEBP_QUALITY, it)) throw IOException("Image encoding failed")
            }
            val name = a.name.substringBeforeLast('.', a.name) + ".webp"
            val thumb = runCatching { thumbnail(bmp, dir, 320) }.getOrNull()
            return Prepared(out, name, "image/webp", "image", bmp.width, bmp.height, thumb)
        } finally {
            bmp.recycle()
        }
    }

    /** Decodes an image upright (EXIF rotation applied) with the long side at most [maxSide]; null if undecodable. */
    fun decode(ctx: Context, uri: Uri, maxSide: Int): Bitmap? {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // With inJustDecodeBounds decodeStream always returns null; only the filled-in bounds matter.
        val stream = cr.openInputStream(uri) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        var bmp = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val rotation = runCatching {
            cr.openInputStream(uri)!!.use { ExifInterface(it).rotationDegrees }
        }.getOrDefault(0)
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bmp.width, bmp.height))
        if (scale < 1f || rotation != 0) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation.toFloat()) }
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            if (rotated != bmp) bmp.recycle()
            bmp = rotated
        }
        return bmp
    }

    const val WEBP_QUALITY = 80

    /** Lossy WebP; before Android 11 the old WEBP format is lossy for quality < 100. */
    @Suppress("DEPRECATION")
    val WEBP: Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP

    private fun videoInfo(f: File, dir: File, a: Attachment): Prepared {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            val thumb = r.getFrameAtTime(0)?.let { frame ->
                try {
                    thumbnail(frame, dir, 480)
                } finally {
                    frame.recycle()
                }
            }
            Prepared(f, a.name, a.mime, "video", w, h, thumb)
        } catch (e: Exception) {
            Prepared(f, a.name, a.mime, "video")
        } finally {
            r.release()
        }
    }

    private fun thumbnail(bitmap: Bitmap, dir: File, maxSide: Int): File? {
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bitmap.width, bitmap.height))
        val width = (bitmap.width * scale).toInt().coerceAtLeast(1)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bitmap, width, height, true)
        val file = File(dir, UUID.randomUUID().toString())
        try {
            if (file.outputStream().use { small.compress(WEBP, WEBP_QUALITY, it) }) return file
            file.delete()
            return null
        } finally {
            if (small !== bitmap) small.recycle()
        }
    }
}
