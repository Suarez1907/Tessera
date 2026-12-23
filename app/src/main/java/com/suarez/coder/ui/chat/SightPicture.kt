@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.chat

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.suarez.coder.ui.coder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val WORDS = "Yapay zekânın gördüğü ekran"
private const val MAX_ZOOM = 6f
internal val SIGHT_HEIGHT = 240.dp

/** Something the agent saw. [load] finds its file. A tap opens it as large as the screen, where two fingers zoom. */
@Composable
internal fun SightPicture(
    sight: String,
    load: suspend (String) -> File?,
    modifier: Modifier = Modifier,
    maxHeight: Dp = SIGHT_HEIGHT,
) {
    val picture by produceState<ImageBitmap?>(null, sight) {
        value = withContext(Dispatchers.IO) { load(sight)?.let { BitmapFactory.decodeFile(it.path) }?.asImageBitmap() }
    }
    var full by remember { mutableStateOf(false) }
    val shown = picture ?: return
    if (full) FullPicture(shown) { full = false }
    val shape = RoundedCornerShape(10.dp)
    Image(
        shown,
        contentDescription = WORDS,
        contentScale = ContentScale.Fit,
        modifier = modifier.heightIn(max = maxHeight).clip(shape).border(0.5.dp, coder.border, shape).clickable { full = true }.testTag("sight_picture"),
    )
}

@Composable
private fun FullPicture(
    picture: ImageBitmap,
    onClose: () -> Unit,
) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding()) {
            Image(
                picture,
                contentDescription = WORDS,
                contentScale = ContentScale.Fit,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, change, _ ->
                                zoom = (zoom * change).coerceIn(1f, MAX_ZOOM)
                                // At its normal size the picture stays in the middle; a larger one can be moved to its edges.
                                val reach = Offset(size.width * (zoom - 1) / 2, size.height * (zoom - 1) / 2)
                                shift = Offset((shift.x + pan.x).coerceIn(-reach.x, reach.x), (shift.y + pan.y).coerceIn(-reach.y, reach.y))
                            }
                        }.pointerInput(Unit) { detectTapGestures(onTap = { onClose() }) }
                        .graphicsLayer {
                            scaleX = zoom
                            scaleY = zoom
                            translationX = shift.x
                            translationY = shift.y
                        }.testTag("sight_picture_full"),
            )
            IconButton(onClick = onClose, modifier = Modifier.align(Alignment.TopEnd)) { Icon(Icons.Outlined.Close, "Kapat", tint = Color.White) }
        }
    }
}
