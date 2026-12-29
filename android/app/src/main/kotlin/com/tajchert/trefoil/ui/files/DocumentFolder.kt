package com.tajchert.trefoil.ui.files

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import com.tajchert.trefoil.core.model.WorkspaceFileKind
import com.tajchert.trefoil.core.model.unwrapLinkDestination
import com.tajchert.trefoil.core.model.workspaceFileKind
import com.tajchert.trefoil.core.model.workspaceFileLinkPath
import com.tajchert.trefoil.ui.DocumentImage
import com.tajchert.trefoil.ui.FileLinks
import com.tajchert.trefoil.ui.LocalDocumentImages
import com.tajchert.trefoil.ui.LocalFileLinks

private val notRelative = Regex("^(?:[A-Za-z][A-Za-z0-9+.-]*:|[/\\\\~#?])")

/**
 * The workspace file [destination] names in the document at [documentPath], relative ones against the document's folder
 * (T3 `FileMarkdownPreview`). Null for anything else and for whatever would leave the workspace [cwd].
 */
internal fun documentLinkPath(destination: String, cwd: String, documentPath: String): String? {
    val target = unwrapLinkDestination(destination)
    if (target.isEmpty()) return null
    if (notRelative.containsMatchIn(target)) return workspaceFileLinkPath(target, cwd)
    // As in the conversation, a name that reads like a host (`example.com`) is no file; `./` and `../` say it is one.
    if (!target.startsWith("./") && !target.startsWith("../") && workspaceFileLinkPath(target, cwd) == null) return null
    val folder = documentPath.substringBeforeLast('/', "")
    // The folder is a real name, not a URL: its `%`, `#` and `?` must survive the destination's decoding.
    val base = listOf(cwd.trimEnd('/', '\\'), folder).filter { it.isNotEmpty() }.joinToString("/")
        .replace("%", "%25").replace("#", "%23").replace("?", "%3F")
    return workspaceFileLinkPath("$base/$target", cwd)
}

/** Lets the Markdown file at [documentPath] link to, and show, the workspace files it names relative to itself. */
@Composable
internal fun DocumentFolder(
    cwd: String,
    documentPath: String,
    connected: Boolean,
    open: (path: String) -> Unit,
    cachedImage: (path: String) -> Bitmap?,
    loadImage: suspend (path: String) -> Bitmap?,
    revision: Int = 0,
    content: @Composable () -> Unit,
) {
    val links = remember(cwd, documentPath, open) { FileLinks({ documentLinkPath(it, cwd, documentPath) }, open) }
    val images: (String) -> DocumentImage? = remember(cwd, documentPath, connected, cachedImage, loadImage, revision) {
        { destination ->
            documentLinkPath(destination, cwd, documentPath)?.takeIf { workspaceFileKind(it) == WorkspaceFileKind.Image }
                ?.let { path -> DocumentImage(path, connected, { cachedImage(path) }, { loadImage(path) }, revision) }
        }
    }
    CompositionLocalProvider(LocalFileLinks provides links, LocalDocumentImages provides images, content = content)
}
