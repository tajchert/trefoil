package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

class AttachmentUploadsTest {
    @Test fun sanitizesUnsafeFileNamesAndInfersMimeTypes() {
        assertEquals("report.pdf", sanitizeAttachmentFileName("../../secret/report\n.pdf"))
        assertEquals("attachment", sanitizeAttachmentFileName(".."))
        assertEquals("attachment", sanitizeAttachmentFileName("   "))
        assertEquals("image/png", normalizeAttachmentMimeType(null, "shot.PNG"))
        assertEquals("application/pdf", normalizeAttachmentMimeType("application/octet-stream", "notes.pdf"))
        assertEquals("application/json", normalizeAttachmentMimeType("application/json; charset=utf-8", "data.bin"))
        assertEquals(OutgoingAttachmentKind.Image, classifyAttachmentKind("image/webp"))
        assertEquals(OutgoingAttachmentKind.File, classifyAttachmentKind("image/svg+xml"))
        assertEquals(OutgoingAttachmentKind.File, classifyAttachmentKind("application/pdf"))
    }

    @Test fun validatesSingleFileAndCombinedMessageLimits() {
        assertTrue(validateAttachmentUploadSpec("empty.txt", "text/plain", 0L).isFailure)
        assertTrue(validateAttachmentUploadSpec("ok.png", "image/png", MAX_IMAGE_ATTACHMENT_BYTES).isSuccess)
        assertTrue(validateAttachmentUploadSpec("huge.png", "image/png", MAX_IMAGE_ATTACHMENT_BYTES + 1L).isFailure)
        assertTrue(validateAttachmentUploadSpec("archive.zip", "application/zip", MAX_FILE_ATTACHMENT_BYTES).isSuccess)
        assertTrue(validateAttachmentUploadSpec("too-big.zip", "application/zip", MAX_FILE_ATTACHMENT_BYTES + 1L).isFailure)

        val nineTenMbImages = List(9) { AttachmentUploadSpec(OutgoingAttachmentKind.Image, "p$it.png", "image/png", 10L * 1024 * 1024) }
        assertNotNull(validateOutgoingAttachments(nineTenMbImages))
        val eightTenMbImages = nineTenMbImages.take(8)
        assertNull(validateOutgoingAttachments(eightTenMbImages))
        val overCount = List(MAX_ATTACHMENT_COUNT + 1) { AttachmentUploadSpec(OutgoingAttachmentKind.File, "f$it.txt", "text/plain", 16L) }
        assertNotNull(validateOutgoingAttachments(overCount))
    }

    @Test fun toStringRedactsSensitiveNamesAndIds() {
        val spec = AttachmentUploadSpec(OutgoingAttachmentKind.File, "secret-design.pdf", "application/pdf", 123L)
        val uploaded = UploadedAttachment(OutgoingAttachmentKind.File, "att_secret_123", "secret-design.pdf", "application/pdf", 123L)
        assertFalse(spec.toString().contains("secret"))
        assertFalse(uploaded.toString().contains("secret"))
        assertTrue(isValidAttachmentId("att_123-abc"))
        assertFalse(isValidAttachmentId("../bad"))
        assertFalse(isValidAttachmentId(""))
    }
}
