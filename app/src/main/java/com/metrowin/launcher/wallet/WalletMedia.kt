package com.metrowin.launcher.wallet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Saves and loads local Wallet card photos and logos in app-private storage. */
object WalletMedia {
    fun savePickedImage(context: Context, uri: Uri, maxDim: Int = 1024): String? = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
            sample *= 2
        }
        val bmp = BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val dir = File(context.filesDir, "wallet_media").apply { mkdirs() }
        val out = File(dir, "${UUID.randomUUID()}.jpg")
        FileOutputStream(out).use { fos ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, fos)
        }
        bmp.recycle()
        out.absolutePath
    }.getOrNull()

    fun saveRawBytes(context: Context, bytes: ByteArray, ext: String = "jpg"): String? = runCatching {
        if (bytes.isEmpty()) return null
        val safeExt = ext.lowercase().filter { it.isLetterOrDigit() }.take(5).ifEmpty { "jpg" }
        val dir = File(context.filesDir, "wallet_media").apply { mkdirs() }
        val out = File(dir, "${UUID.randomUUID()}.$safeExt")
        FileOutputStream(out).use { it.write(bytes) }
        out.absolutePath
    }.getOrNull()

    fun loadBitmap(path: String): Bitmap? {
        if (path.isBlank()) return null
        val f = File(path)
        if (!f.exists()) return null
        return runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull()
    }
}
