package com.tajchert.trefoil.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class IncomingShareTest {
    private val pkg = "com.tajchert.trefoil"
    private fun content(name: String, authority: String = "media.provider") = Uri.parse("content://$authority/images/$name")
    private val types = mutableMapOf<Uri, String?>()
    private val sizes = mutableMapOf<Uri, Long?>()
    private fun parse(intent: Intent?) = parseIncomingShare(intent, pkg, { if (types.containsKey(it)) types[it] else "image/png" }, { sizes[it] })
    private fun text(body: String?, subject: String? = null) = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; body?.let { putExtra(Intent.EXTRA_TEXT, it) }; subject?.let { putExtra(Intent.EXTRA_SUBJECT, it) } }
    private fun image(uri: Uri) = Intent(Intent.ACTION_SEND).apply { type = "image/png"; putExtra(Intent.EXTRA_STREAM, uri) }
    private fun multiple(vararg uris: Uri) = Intent(Intent.ACTION_SEND_MULTIPLE).apply { type = "image/*"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris.toList())) }

    @Test fun textShareKeepsTheText() {
        val share = parse(text("https://example.com/page"))!!
        assertEquals("https://example.com/page", share.text)
        assertTrue(share.images.isEmpty()); assertEquals(0, share.skipped); assertFalse(share.truncated)
    }

    @Test fun subjectLeadsTheTextUnlessItIsAlreadyThere() {
        assertEquals("Title\n\nbody", parse(text("body", subject = "Title"))!!.text)
        assertEquals("Title and more", parse(text("Title and more", subject = "Title"))!!.text)
        assertEquals("Only subject", parse(text(null, subject = "Only subject").apply { putExtra(Intent.EXTRA_TEXT, "") })!!.text)
    }

    @Test fun controlCharactersAreStrippedButNewlinesStay() {
        assertEquals("a\nb\tc", parse(text("a\r\nb\tc\u0000\u0007"))!!.text)
    }

    @Test fun longTextIsCutAndFlagged() {
        val share = parse(text("x".repeat(ShareLimits.MAX_TEXT_CHARS + 500)))!!
        assertEquals(ShareLimits.MAX_TEXT_CHARS, share.text!!.length); assertTrue(share.truncated)
    }

    @Test fun cutDoesNotSplitASurrogatePair() {
        val body = "a".repeat(ShareLimits.MAX_TEXT_CHARS - 1) + "\uD83D\uDE00tail"
        val text = parse(text(body))!!.text!!
        assertEquals(ShareLimits.MAX_TEXT_CHARS - 1, text.length)
        assertFalse(Character.isHighSurrogate(text.last()))
    }

    @Test fun singleImageIsAccepted() {
        val uri = content("1")
        assertEquals(listOf(uri), parse(image(uri))!!.images)
    }

    @Test fun multipleImagesAreAcceptedInOrderWithoutDuplicates() {
        val a = content("a"); val b = content("b")
        assertEquals(listOf(a, b), parse(multiple(a, b, a))!!.images)
    }

    @Test fun clipDataUrisAreReadToo() {
        val uri = content("clip")
        val intent = Intent(Intent.ACTION_SEND).apply { type = "image/png"; clipData = ClipData.newRawUri("", uri) }
        assertEquals(listOf(uri), parse(intent)!!.images)
    }

    @Test fun clipDataTextIsUsedWhenExtraTextIsMissing() {
        val intent = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; clipData = ClipData.newPlainText("", "from clip") }
        assertEquals("from clip", parse(intent)!!.text)
    }

    @Test fun fileSchemeIsRefusedAndCounted() {
        val share = parse(multiple(Uri.parse("file:///sdcard/secret.png"), content("ok")))!!
        assertEquals(1, share.images.size); assertEquals(1, share.skipped)
    }

    @Test fun ourOwnProviderIsRefused() {
        val own = content("x", authority = "$pkg.attachments")
        val debugOwn = content("x", authority = "$pkg.debug.attachments")
        val lookalike = content("x", authority = "${pkg}evil.provider")
        val share = parse(multiple(own, debugOwn, lookalike))!!
        assertEquals(listOf(lookalike), share.images); assertEquals(2, share.skipped)
    }

    @Test fun userInfoAndPortCannotHideOurProvider() {
        val asOtherUser = Uri.parse("content://0@${pkg}.attachments/x")
        val withPort = Uri.parse("content://${pkg}.attachments:80/x")
        val trailingDot = Uri.parse("content://${pkg}.attachments./x")
        val otherUserOfOthers = Uri.parse("content://0@media.provider/x")
        val share = parse(multiple(asOtherUser, withPort, trailingDot, otherUserOfOthers))!!
        assertTrue(share.images.toString(), share.images.isEmpty()); assertEquals(4, share.skipped)
    }

    @Test fun lookupsAreBoundedWhateverTheSenderListed() {
        val uris = (1..500).map { content("$it") }
        var lookups = 0
        val share = parseIncomingShare(multiple(*uris.toTypedArray()), pkg, { lookups++; "image/png" }, { null })!!
        assertEquals(ShareLimits.MAX_IMAGES, share.images.size)
        assertEquals(500 - ShareLimits.MAX_IMAGES, share.skipped)
        assertEquals(ShareLimits.MAX_IMAGES, lookups)
    }

    @Test fun shareIntentCheckIsCheapAndStrict() {
        assertTrue(isShareIntent(text("x"))); assertFalse(isShareIntent(Intent(Intent.ACTION_VIEW))); assertFalse(isShareIntent(null))
        assertFalse(isShareIntent(text("x").apply { addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) }))
    }

    @Test fun uriWithoutAuthorityOrOverlongIsRefused() {
        assertNull(parse(image(Uri.parse("content:///no-authority")))!!.images.firstOrNull())
        val long = Uri.parse("content://media.provider/" + "a".repeat(ShareLimits.MAX_URI_CHARS))
        assertEquals(1, parse(image(long))!!.skipped)
    }

    @Test fun nonImageTypesAreRefused() {
        val pdf = content("doc"); types[pdf] = "application/pdf"
        val svg = content("svg"); types[svg] = "image/svg+xml"
        val unknown = content("unknown"); types[unknown] = null
        val share = parse(multiple(pdf, svg, unknown, content("ok")))!!
        assertEquals(1, share.images.size); assertEquals(3, share.skipped)
    }

    @Test fun unknownProviderTypeFallsBackToTheIntentsConcreteType() {
        val uri = content("typed"); types[uri] = ""
        val intent = Intent(Intent.ACTION_SEND).apply { type = "image/jpeg"; putExtra(Intent.EXTRA_STREAM, uri) }
        assertEquals(listOf(uri), parseIncomingShare(intent, pkg, { types[it] }, { null })!!.images)
        val wildcard = Intent(Intent.ACTION_SEND).apply { type = "image/*"; putExtra(Intent.EXTRA_STREAM, uri) }
        assertEquals(1, parseIncomingShare(wildcard, pkg, { types[it] }, { null })!!.skipped)
    }

    @Test fun convertibleImageTypesAreAccepted() {
        val heic = content("heic"); types[heic] = "image/heic"
        val avif = content("avif"); types[avif] = "IMAGE/AVIF; charset=x"
        assertEquals(listOf(heic, avif), parse(multiple(heic, avif))!!.images)
    }

    @Test fun oversizedSourceIsRefused() {
        val big = content("big"); sizes[big] = ShareLimits.MAX_SOURCE_BYTES + 1
        val edge = content("edge"); sizes[edge] = ShareLimits.MAX_SOURCE_BYTES
        val share = parse(multiple(big, edge))!!
        assertEquals(listOf(edge), share.images); assertEquals(1, share.skipped)
    }

    @Test fun imageCountIsCapped() {
        val uris = (1..ShareLimits.MAX_IMAGES + 3).map { content("n$it") }
        val share = parse(multiple(*uris.toTypedArray()))!!
        assertEquals(uris.take(ShareLimits.MAX_IMAGES), share.images); assertEquals(3, share.skipped)
    }

    @Test fun textAndImageTogether() {
        val uri = content("both")
        val intent = image(uri).apply { putExtra(Intent.EXTRA_TEXT, "caption") }
        val share = parse(intent)!!
        assertEquals("caption", share.text); assertEquals(listOf(uri), share.images)
    }

    @Test fun onlyRefusedItemsStillReportSoTheUserIsTold() {
        val share = parse(image(Uri.parse("file:///x.png")))
        assertNotNull(share); assertTrue(share!!.isEmpty); assertEquals(1, share.skipped)
    }

    @Test fun nothingUsableIsNull() {
        assertNull(parse(text(null)))
        assertNull(parse(text("   \n  ")))
    }

    @Test fun otherActionsAndReplayedIntentsAreIgnored() {
        assertNull(parse(null))
        assertNull(parse(Intent(Intent.ACTION_VIEW).apply { putExtra(Intent.EXTRA_TEXT, "x") }))
        assertNull(parse(Intent(Intent.ACTION_MAIN)))
        assertNull(parse(text("hello").apply { addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) }))
    }

    @Test fun malformedExtrasDoNotCrash() {
        // EXTRA_STREAM holding a string and EXTRA_TEXT holding a number are what a buggy sender produces.
        val intent = Intent(Intent.ACTION_SEND).apply { type = "image/png"; putExtra(Intent.EXTRA_STREAM, "not-a-uri"); putExtra(Intent.EXTRA_TEXT, 42) }
        assertNull(parse(intent))
    }

    @Test fun lookupsThatThrowAreTreatedAsUnknown() {
        val uri = content("boom")
        val intent = image(uri)
        val share = parseIncomingShare(intent, pkg, { throw SecurityException("no grant") }, { throw SecurityException("no grant") })
        assertEquals(1, share!!.skipped)
    }
}
