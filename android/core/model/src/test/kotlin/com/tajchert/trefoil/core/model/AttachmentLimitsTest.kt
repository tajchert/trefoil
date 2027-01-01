package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AttachmentLimitsTest {
    private val images = AttachmentUploadSupport()
    private val files = AttachmentUploadSupport(maxFileBytes = 5L * 1024 * 1024)

    @Test fun fitImageSizeScalesTheLongestEdgeTo2000() {
        assertNull(AttachmentLimits.fitImageSize(2000, 1500))
        assertNull(AttachmentLimits.fitImageSize(10, 10))
        assertEquals(Pair(2000, 1500), AttachmentLimits.fitImageSize(4000, 3000))
        assertEquals(Pair(1125, 2000), AttachmentLimits.fitImageSize(3024, 5376))
        assertEquals("A sliver keeps one pixel", Pair(2000, 1), AttachmentLimits.fitImageSize(100_000, 2))
    }

    @Test fun safeNameDropsPathsAndControlCharacters() {
        assertEquals("photo.jpg", AttachmentLimits.safeName("  /storage/emulated/0/DCIM/photo.jpg "))
        assertEquals("report.pdf", AttachmentLimits.safeName("C:\\docs\\report.pdf"))
        assertEquals("ab.txt", AttachmentLimits.safeName("a\u0000b.txt\n"))
        assertEquals(255, AttachmentLimits.safeName("x".repeat(400))!!.length)
        assertNull(AttachmentLimits.safeName("   "))
        assertNull(AttachmentLimits.safeName("dir/.."))
    }

    @Test fun refusalMirrorsTheServerInput() {
        assertNull(AttachmentLimits.refusal(AttachmentKind.Image, "a.png", "image/PNG", 1024, images))
        assertNotNull("Images are GIF, JPEG, PNG or WebP", AttachmentLimits.refusal(AttachmentKind.Image, "a.heic", "image/heic", 1024, images))
        assertNotNull(AttachmentLimits.refusal(AttachmentKind.Image, "a.png", "image/png", AttachmentLimits.MAX_IMAGE_BYTES + 1, images))
        assertNotNull("Empty files are refused", AttachmentLimits.refusal(AttachmentKind.Image, "a.png", "image/png", 0, images))
        assertNotNull(AttachmentLimits.refusal(AttachmentKind.Image, " ", "image/png", 10, images))
        assertEquals("This server does not accept file attachments", AttachmentLimits.refusal(AttachmentKind.File, "a.pdf", "application/pdf", 10, images))
        assertNull(AttachmentLimits.refusal(AttachmentKind.File, "a.pdf", "application/pdf", 5L * 1024 * 1024, files))
        assertEquals("'a.pdf' is larger than 5 MB", AttachmentLimits.refusal(AttachmentKind.File, "a.pdf", "application/pdf", 5L * 1024 * 1024 + 1, files))
        assertNotNull(AttachmentLimits.refusal(AttachmentKind.File, "a.pdf", "x".repeat(101), 10, files))
    }

    @Test fun messageRefusalCapsCountAndImageTotal() {
        fun image(size: Long) = UploadedAttachment(AttachmentKind.Image, "id", "a.png", "image/png", size)
        assertNull(AttachmentLimits.messageRefusal(List(8) { image(10L * 1024 * 1024) }))
        assertNotNull(AttachmentLimits.messageRefusal(List(9) { image(10L * 1024 * 1024) }))
        assertNull("Files do not count toward the image total", AttachmentLimits.messageRefusal(List(3) { UploadedAttachment(AttachmentKind.File, "id", "a.zip", "application/zip", 40L * 1024 * 1024) }))
        assertNull("A file with an image type is still a file", AttachmentLimits.messageRefusal(List(3) { UploadedAttachment(AttachmentKind.File, "id", "a.png", "image/png", 40L * 1024 * 1024) }))
        assertNotNull(AttachmentLimits.messageRefusal(List(101) { image(1) }))
    }
}
