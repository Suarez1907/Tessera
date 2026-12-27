package com.suarez.coder.ui.film

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Hands films on to the gallery and to other apps. */
internal object FilmFiles {
    /** Puts the film into the gallery and says so. Before Android 10 other apps take it over the share sheet. */
    suspend fun keep(
        context: Context,
        film: File,
        title: String,
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            share(context, film, title)
            return "Paylaşım menüsünden kaydedebilirsin."
        }
        return runCatchingCancellable {
            withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val values =
                    ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, fileName(title))
                        put(MediaStore.Video.Media.MIME_TYPE, MIME)
                        put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Tessera")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                val place = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("galeri yer vermedi")
                val written = runCatching { resolver.openOutputStream(place)!!.use { out -> film.inputStream().use { it.copyTo(out) } } }
                if (written.isFailure) resolver.delete(place, null, null)
                written.getOrThrow()
                resolver.update(place, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            }
            "Galeriye kaydedildi (Movies/Tessera)."
        }.getOrElse { "Kaydedilemedi: ${it.message}" }
    }

    fun share(
        context: Context,
        film: File,
        title: String,
    ) {
        val place = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", film, fileName(title))
        val send = Intent(Intent.ACTION_SEND).setType(MIME).putExtra(Intent.EXTRA_STREAM, place).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri(title, place)
        context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    /** The title without what a file name cannot hold. */
    internal fun fileName(title: String): String = title.map { if (it.isLetterOrDigit() || it in " -_") it else ' ' }.joinToString("").trim().replace(Regex(" +"), " ").take(MAX_NAME).ifBlank { "Tessera" } + ".mp4"

    private const val MIME = "video/mp4"
    private const val MAX_NAME = 60
}
