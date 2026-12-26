/* Incoming Android share (ACTION_SEND / SEND_MULTIPLE) adapted in spirit from T3 Code mobile's share intake (MIT).
 * Copyright (c) 2026 T3 Tools Inc. See licenses/T3-Code-MIT.txt.
 */
package com.tajchert.trefoil.share

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import com.tajchert.trefoil.core.model.AttachmentLimits

/** Bounds on what another app may hand us; anything beyond is dropped and counted in [IncomingShare.skipped]. */
object ShareLimits {
    const val MAX_TEXT_CHARS = 50_000
    const val MAX_IMAGES = 10
    const val MAX_SOURCE_BYTES = 64L * 1024 * 1024
    const val MAX_URI_CHARS = 2048
    /** Most URIs looked at (type and size queries) per share; the rest are counted as skipped without any lookup. */
    const val MAX_CANDIDATES = 50
}

/**
 * What a share carried after validation. [text] is control-character-free and at most [ShareLimits.MAX_TEXT_CHARS] long
 * ([truncated] says it was cut); [images] are `content://` URIs of other apps' providers only; [skipped] counts items
 * refused (type, size, scheme, our own provider, over the cap). URIs are never shown to the user.
 */
data class IncomingShare(val text: String?, val images: List<Uri>, val skipped: Int, val truncated: Boolean) {
    val isEmpty: Boolean get() = text == null && images.isEmpty()
}

/** Image types the composer sends as they are, plus those it converts to JPEG first (see AndroidAttachmentReader). */
private val CONVERTIBLE_IMAGE_MIMES = setOf("image/heic", "image/heif", "image/avif", "image/bmp")

private val GENERIC_MIMES = setOf("application/octet-stream", "binary/octet-stream", "application/unknown", "video/mp2t", "video/vnd.dlna.mpeg-tts")
private val HEIC_NAME = Regex("\\.hei[cf]$", RegexOption.IGNORE_CASE)

/**
 * [mime] as the provider reported it, or `image/heic` for a `.heic`/`.heif` file it gave no or only a generic type
 * (T3 Code `isHeicImage`, MIT). [name] is only asked for in that case.
 */
internal fun heicAwareMime(mime: String?, name: () -> String?): String? {
    val lower = mime?.substringBefore(';')?.trim()?.lowercase()
    if (!lower.isNullOrEmpty() && lower !in GENERIC_MIMES) return mime
    return if (name()?.let(HEIC_NAME::containsMatchIn) == true) "image/heic" else mime
}

internal fun isShareableImageMime(mime: String?): Boolean {
    val lower = mime?.lowercase()?.substringBefore(';')?.trim() ?: return false
    return AttachmentLimits.isSupportedImageMime(lower) || lower in CONVERTIBLE_IMAGE_MIMES
}

/** True for a share action that was not replayed from the recents list; the cheap check before the (slow) provider lookups. */
fun isShareIntent(intent: Intent?): Boolean {
    intent ?: return false
    val action = runCatching { intent.action }.getOrNull()
    return (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE) && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
}

/**
 * Validates a share [intent] from another app. Pure apart from the two lookups, so it is unit-tested directly:
 * [typeOf] is `ContentResolver.getType` and [sizeOf] the provider's reported size, both null when unknown.
 * Returns null when [intent] is not a share, was replayed from the recents list, or carried nothing usable
 * and nothing that was refused.
 *
 * Extras and ClipData come from an untrusted app: they are read defensively (a malformed parcelable must not crash the
 * activity), `file://` and our own provider's URIs are refused (no path leaks, no reading our own staging files), and a
 * nested intent is never forwarded anywhere.
 */
fun parseIncomingShare(intent: Intent?, ownPackage: String, typeOf: (Uri) -> String?, sizeOf: (Uri) -> Long?): IncomingShare? {
    intent ?: return null
    val action = runCatching { intent.action }.getOrNull()
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
    if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    val intentType = runCatching { intent.type }.getOrNull()

    var text: String? = null
    var truncated = false
    val candidates = LinkedHashSet<Uri>()
    var skipped = 0

    runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()?.let { raw ->
        val subject = runCatching { intent.getStringExtra(Intent.EXTRA_SUBJECT) }.getOrNull()
        val (clean, cut) = cleanShareText(raw, subject)
        text = clean; truncated = cut
    }

    runCatching { IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()?.let { candidates += it }
    runCatching { IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) }.getOrNull()?.forEach { if (it != null) candidates += it }
    // ClipData is what senders increasingly use; the same URIs usually appear in both, and the set de-duplicates them.
    runCatching { intent.clipData }.getOrNull()?.let { clip ->
        for (i in 0 until clip.itemCount) runCatching { clip.getItemAt(i).uri }.getOrNull()?.let { candidates += it }
    }
    if (text == null) {
        // A text share that only travels in ClipData (some senders put the text there and nothing in EXTRA_TEXT).
        runCatching { intent.clipData }.getOrNull()?.let { clip ->
            val joined = (0 until clip.itemCount).mapNotNull { runCatching { clip.getItemAt(it).text?.toString() }.getOrNull()?.takeIf { s -> s.isNotBlank() } }.joinToString("\n")
            if (joined.isNotBlank()) cleanShareText(joined, null).let { (clean, cut) -> text = clean; truncated = cut }
        }
    }

    val images = ArrayList<Uri>()
    // Every lookup below is a provider round trip: bound them before the first one, whatever the sender listed.
    skipped += (candidates.size - ShareLimits.MAX_CANDIDATES).coerceAtLeast(0)
    for (uri in candidates.take(ShareLimits.MAX_CANDIDATES)) {
        if (images.size >= ShareLimits.MAX_IMAGES) { skipped++; continue }
        if (!acceptableShareUri(uri, ownPackage)) { skipped++; continue }
        // A provider that refuses the lookup (no grant, crashed) will refuse the read too: count the item as refused.
        val lookedUp = runCatching { typeOf(uri) }.getOrElse { skipped++; continue }
        val mime = lookedUp?.takeIf { it.isNotBlank() && !it.equals("application/octet-stream", true) } ?: intentType?.takeIf { !it.contains('*') }
        if (!isShareableImageMime(mime)) { skipped++; continue }
        val size = runCatching { sizeOf(uri) }.getOrElse { skipped++; continue }
        if (size != null && size > ShareLimits.MAX_SOURCE_BYTES) { skipped++; continue }
        images += uri
    }
    val finalText = text?.takeIf { it.isNotBlank() }
    if (finalText == null && images.isEmpty() && skipped == 0) return null
    return IncomingShare(finalText, images, skipped, truncated)
}

/** Only `content://` URIs of another app's provider: a `file://` URI leaks a path, and our own authorities are not the sender's to name. */
internal fun acceptableShareUri(uri: Uri, ownPackage: String): Boolean {
    val text = runCatching { uri.toString() }.getOrNull() ?: return false
    if (text.length > ShareLimits.MAX_URI_CHARS) return false
    if (uri.scheme != "content") return false
    // `content://0@our.authority/..` names our provider as another user; reject any userinfo and compare the bare host.
    if (uri.userInfo != null) return false
    val host = uri.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotBlank() } ?: return false
    val own = ownPackage.lowercase()
    return host != own && !host.startsWith("$own.")
}

/** Drops control characters but keeps newlines and tabs, prepends the subject when the text does not already carry it, and caps the length. */
internal fun cleanShareText(raw: String, subject: String?): Pair<String?, Boolean> {
    val body = buildString(raw.length) {
        for (ch in raw) when {
            ch == '\r' -> {}
            ch == '\n' || ch == '\t' -> append(ch)
            ch.isISOControl() -> {}
            else -> append(ch)
        }
    }.trim()
    val subj = subject?.filterNot { it.isISOControl() }?.trim()?.takeIf { it.isNotEmpty() }
    val joined = if (subj != null && !body.contains(subj)) (if (body.isEmpty()) subj else "$subj\n\n$body") else body
    if (joined.isEmpty()) return null to false
    if (joined.length <= ShareLimits.MAX_TEXT_CHARS) return joined to false
    // Do not split a surrogate pair at the cut.
    var end = ShareLimits.MAX_TEXT_CHARS
    if (Character.isHighSurrogate(joined[end - 1])) end--
    return joined.substring(0, end) to true
}
