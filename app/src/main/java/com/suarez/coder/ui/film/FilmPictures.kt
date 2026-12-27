package com.suarez.coder.ui.film

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.suarez.coder.ui.FilmController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The picture of a version, or null while it is not there. */
@Composable
internal fun posterOf(
    films: FilmController,
    id: String,
    version: Int,
): ImageBitmap? {
    val poster by produceState<ImageBitmap?>(null, id, version) {
        if (version > 0) {
            value =
                withContext(Dispatchers.IO) {
                    films.poster(id, version)?.let { BitmapFactory.decodeFile(it.path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }) }?.asImageBitmap()
                }
        }
    }
    return poster
}
