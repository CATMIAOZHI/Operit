package com.ai.assistance.operit.ui.features.orbit

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImagePainter
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.ai.assistance.operit.ui.common.markdown.LocalMarkdownSnapshot
import java.lang.ref.WeakReference

/**
 * The still photos read so far, each in the widest size shown. The places that show a photo keep it
 * in memory; it goes when the last of them does. Its name stays, so a photo that is still shown
 * somewhere never turns back into one that has to be read first.
 */
private val photos = mutableStateMapOf<String, WeakReference<Bitmap>>()

/** Whether [uri] has been read and does not move. A GIF never counts: only one place may play it. */
internal fun isStillPhoto(uri: String): Boolean = uri in photos

/**
 * An avatar's photo, [size] dp wide. As soon as one place has read it, all others show it too, also
 * those still reading it themselves. [fallback] shows when it cannot be read.
 */
@Composable
internal fun OrbitPhoto(
    uri: String,
    size: Int,
    contentScale: ContentScale,
    modifier: Modifier = Modifier,
    fallback: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val pixels = with(LocalDensity.current) { size.dp.roundToPx() }
    // Photos read for the screen can live on the graphics chip, and a chat picture is drawn without it: one of
    // them there makes the whole picture fail. So a chat picture reads its own, through its own loader.
    val onScreen = LocalMarkdownSnapshot.current == null
    // One in memory that is large enough is all there is to show: every new avatar gets a new file.
    val held = remember(uri, pixels, onScreen) {
        if (onScreen) photos[uri]?.get()?.takeIf { minOf(it.width, it.height) >= pixels } else null
    }
    if (held != null) {
        Image(remember(held) { BitmapPainter(held.asImageBitmap()) }, contentDescription = null, modifier = modifier,
            contentScale = contentScale)
        return
    }
    val request = remember(context, uri, pixels) {
        // With its size given it is read at once, not only when first drawn: the copy that moves
        // between the chat and the profile is ready before it is needed.
        ImageRequest.Builder(context).data(Uri.parse(uri)).size(pixels).crossfade(false).build()
    }
    val own = rememberAsyncImagePainter(
        model = request,
        onSuccess = { if (onScreen) keepPhoto(uri, it.result.drawable) },
        contentScale = contentScale,
    )
    val known = if (onScreen) photos[uri]?.get() else null
    val shared = remember(known) { known?.let { BitmapPainter(it.asImageBitmap()) } }
    val state = own.state
    val painter = if (state is AsyncImagePainter.State.Success) own else shared ?: own
    if (state is AsyncImagePainter.State.Error && shared == null) fallback()
    else Image(painter, contentDescription = null, modifier = modifier, contentScale = contentScale)
}

private fun keepPhoto(uri: String, drawable: Drawable) {
    val photo = (drawable as? BitmapDrawable)?.bitmap ?: return
    val known = photos[uri]?.get()
    if (known == null || known.width < photo.width) photos[uri] = WeakReference(photo)
}
