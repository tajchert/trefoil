package com.tajchert.trefoil.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.center
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tajchert.trefoil.core.model.RemoteFileReference
import com.tajchert.trefoil.downloads.DownloadKey
import com.tajchert.trefoil.downloads.DownloadStatus
import com.tajchert.trefoil.downloads.isInlineImage
import com.tajchert.trefoil.ui.adaptive.TfIconButton
import com.tajchert.trefoil.ui.adaptive.handPointer
import com.tajchert.trefoil.ui.adaptive.focusRing

private sealed interface ImageLoad {
    data object Loading : ImageLoad
    data object Failed : ImageLoad
    data class Ready(val bitmap: Bitmap) : ImageLoad
}

/** Shows image references inline when a loader is available; every other case is the plain download card. */
@Composable
internal fun InlineOrCard(reference: RemoteFileReference, modifier: Modifier = Modifier) {
    val ui = LocalFileDownloadUi.current
    val loader = ui.imageLoader
    val environment = ui.environmentId
    val thread = ui.threadId
    if (loader == null || environment == null || thread == null || !reference.isInlineImage()) {
        DownloadFileCard(reference, modifier); return
    }
    var load by remember(reference.identity, environment, thread) {
        mutableStateOf<ImageLoad>(loader.cached(reference, environment, thread)?.let { ImageLoad.Ready(it) } ?: ImageLoad.Loading)
    }
    // Fetches only while connected; leaving the thread disposes the effect, which cancels the transfer.
    LaunchedEffect(reference.identity, environment, thread, ui.canDownload) {
        if (load is ImageLoad.Ready || !ui.canDownload) return@LaunchedEffect
        val bitmap = loader.load(reference, environment, thread)
        load = if (bitmap != null) ImageLoad.Ready(bitmap) else ImageLoad.Failed
    }
    when (val current = load) {
        ImageLoad.Failed -> DownloadFileCard(reference, modifier)
        ImageLoad.Loading -> InlineImageLoading(ui.canDownload, modifier)
        is ImageLoad.Ready -> LoadedImageContent(reference, remember(current.bitmap) { current.bitmap.asImageBitmap() }, modifier)
    }
}

/** A workspace image a previewed Markdown file names: [path] is workspace-relative, [load] fetches it. */
internal class DocumentImage(val path: String, val connected: Boolean, val cached: () -> Bitmap?, val load: suspend () -> Bitmap?, val revision: Int = 0)

/** How the previewed Markdown file draws the image at a destination; null (no document, or not a workspace image) keeps the label line. */
internal val LocalDocumentImages = staticCompositionLocalOf<((destination: String) -> DocumentImage?)?> { null }

/** The image once loaded, tappable full screen; [failed] when it cannot be read. */
@Composable
internal fun DocumentImageContent(source: DocumentImage, modifier: Modifier, failed: @Composable () -> Unit) {
    var load by remember(source.path, source.revision) { mutableStateOf(source.cached()?.let { ImageLoad.Ready(it) } ?: ImageLoad.Loading) }
    LaunchedEffect(source.path, source.revision, source.connected) {
        if (load is ImageLoad.Ready || !source.connected) return@LaunchedEffect
        val bitmap = source.load()
        load = if (bitmap != null) ImageLoad.Ready(bitmap) else ImageLoad.Failed
    }
    when (val current = load) {
        ImageLoad.Failed -> failed()
        ImageLoad.Loading -> InlineImageLoading(source.connected, modifier)
        is ImageLoad.Ready -> {
            val image = remember(current.bitmap) { current.bitmap.asImageBitmap() }
            val name = source.path.substringAfterLast('/')
            var fullScreen by rememberSaveable(source.path) { mutableStateOf(false) }
            val shape = RoundedCornerShape(14.dp)
            Image(image, name, modifier.fillMaxWidth().aspectRatio((image.width.toFloat() / image.height).coerceIn(0.5f, 3f))
                .clip(shape).background(Tf.colors.s1).border(1.dp, Tf.colors.line, shape)
                .clickable(onClickLabel = "Open image full screen") { fullScreen = true }.focusRing().handPointer(), contentScale = ContentScale.Fit)
            if (fullScreen) FullScreenImage(name, image) { fullScreen = false }
        }
    }
}

/** Stateless placeholder shown while an inline image is fetched. */
@Composable
internal fun InlineImageLoading(canDownload: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().aspectRatio(1.6f).clip(RoundedCornerShape(14.dp)).background(Tf.colors.s1).border(1.dp, Tf.colors.line, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) { if (canDownload) CircularProgressIndicator(Modifier.size(22.dp), color = Tf.colors.muted, strokeWidth = 2.dp) }
}

/** Stateless loaded image with its download overlay; takes a decoded bitmap so it can be previewed. */
@Composable
internal fun LoadedImageContent(reference: RemoteFileReference, image: ImageBitmap, modifier: Modifier = Modifier) {
    val ui = LocalFileDownloadUi.current
    val shape = RoundedCornerShape(14.dp)
    val ratio = (image.width.toFloat() / image.height).coerceIn(0.5f, 3f)
    var fullScreen by rememberSaveable(reference.identity) { mutableStateOf(false) }
    val key = ui.environmentId?.let { e -> ui.threadId?.let { DownloadKey(e, it, reference.identity) } }
    val state = ui.downloads[key]
    val saved = state?.status == DownloadStatus.Complete
    val saving = state?.status == DownloadStatus.Downloading
    Box(modifier.fillMaxWidth().aspectRatio(ratio).clip(shape).background(Tf.colors.s1).border(1.dp, Tf.colors.line, shape)
        .clickable(onClickLabel = "Open image full screen") { fullScreen = true }.focusRing().handPointer()) {
        Image(image, reference.fileName, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        Box(Modifier.align(Alignment.BottomEnd).padding(8.dp).size(36.dp).clip(CircleShape).background(Color.Black.copy(alpha = .55f)), contentAlignment = Alignment.Center) {
            when {
                saving -> CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                saved -> Icon(Icons.Default.Check, "Saved ${reference.fileName} to Downloads", Modifier.size(18.dp), tint = Color.White)
                else -> TfIconButton(
                    Icons.Default.Download, "Download ${reference.fileName}",
                    onClick = { ui.environmentId?.let { e -> ui.threadId?.let { t -> ui.onDownload(e, t, reference) } } },
                    enabled = ui.canDownload && key != null, iconSize = 18.dp, tint = Color.White,
                )
            }
        }
    }
    if (fullScreen) FullScreenImage(reference.fileName, image) { fullScreen = false }
}

/** Zoom of the full-screen picture: [scale] about the view's centre, then moved by [offset] pixels. */
internal data class ImageZoom(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    /** Double-tap: back to fitted when zoomed, otherwise closer with the tapped point staying under the finger. */
    fun doubleTap(tap: Offset, view: Size, image: Size): ImageZoom =
        if (scale > 1f) ImageZoom() else ImageZoom(2.5f, (tap - view.center) * (1f - 2.5f)).within(view, image)

    fun transform(pan: Offset, zoom: Float, view: Size, image: Size): ImageZoom =
        ImageZoom((scale * zoom).coerceIn(1f, 6f), offset + pan).within(view, image)

    /** Pans only as far as the letterboxed picture itself overflows the view. */
    private fun within(view: Size, image: Size): ImageZoom {
        val fit = minOf(view.width / image.width, view.height / image.height)
        val x = maxOf(0f, (image.width * fit * scale - view.width) / 2)
        val y = maxOf(0f, (image.height * fit * scale - view.height) / 2)
        return copy(offset = Offset(offset.x.coerceIn(0f - x, x), offset.y.coerceIn(0f - y, y)))
    }
}

@Composable
private fun FullScreenImage(name: String, image: ImageBitmap, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var zoomed by remember { mutableStateOf(ImageZoom()) }
        val picture = Size(image.width.toFloat(), image.height.toFloat())
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            // The gestures sit outside the layer, so their positions stay put while the picture zooms and pans.
            Image(image, name, Modifier.fillMaxSize()
                .pointerInput(image) { detectTapGestures(onDoubleTap = { tap -> zoomed = zoomed.doubleTap(tap, size.toSize(), picture) }) }
                .pointerInput(image) { detectTransformGestures { _, pan, zoom, _ -> zoomed = zoomed.transform(pan, zoom, size.toSize(), picture) } }
                .graphicsLayer { scaleX = zoomed.scale; scaleY = zoomed.scale; translationX = zoomed.offset.x; translationY = zoomed.offset.y },
                contentScale = ContentScale.Fit)
            Box(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp)) { TfIconButton(Icons.Default.Close, "Close image", onClose, tint = Color.White) }
        }
    }
}
