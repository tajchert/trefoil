package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class AttachmentUploadTest {
    private val payload = "hello-attachment-bytes".toByteArray()
    private val spec = AttachmentUploadSpec(OutgoingAttachmentKind.File, "notes.txt", "text/plain", payload.size.toLong())

    @Test fun streamsSignedUploadWithoutBearerAndWithExactContentLength() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200))
            val progress = mutableListOf<AttachmentUploadProgress>()
            SignedAttachmentUploader(OkHttpClient()).upload(
                environment = SavedEnvironment("e", "test", server.url("/").toString(), "secret-token"),
                relativeUrl = "/api/attachments/upload/payload.signature",
                spec = spec,
                openInput = { ByteArrayInputStream(payload) },
                onProgress = { progress += it },
                isCurrent = { true },
            )
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/attachments/upload/payload.signature", request.path)
            assertNull(request.getHeader("Authorization"))
            assertEquals(payload.size.toString(), request.getHeader("Content-Length"))
            assertArrayEquals(payload, request.body.readByteArray())
            assertEquals(payload.size.toLong(), progress.last().bytesUploaded)
        }
    }

    @Test fun rejectsUntrustedUploadRoutesBeforeSendingAnyRequest() = runBlocking {
        MockWebServer().use { server ->
            val env = SavedEnvironment("e", "test", server.url("/").toString(), "secret-token")
            val badRoutes = listOf(
                "https://evil.test/api/attachments/upload/a.b",
                "//evil.test/api/attachments/upload/a.b",
                "/api/assets/signed/file.txt",
                "/api/attachments/upload/../secret",
                "/api/attachments/upload/a.b?x=1",
                "/api/attachments/upload/a.b#frag",
                "/api/attachments/upload/..",
                "/api/attachments/upload/a/b",
            )
            for (route in badRoutes) {
                try {
                    SignedAttachmentUploader(OkHttpClient()).upload(env, route, spec, { ByteArrayInputStream(payload) }, {}, { true })
                    fail("Untrusted upload route accepted: $route")
                } catch (_: IllegalStateException) {
                }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun rejectsRedirectsSizeMismatchAndStaleContext() = runBlocking {
        MockWebServer().use { server ->
            val env = SavedEnvironment("e", "test", server.url("/").toString(), "secret-token")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/leak"))
            try {
                SignedAttachmentUploader(OkHttpClient()).upload(env, "/api/attachments/upload/a.b", spec, { ByteArrayInputStream(payload) }, {}, { true })
                fail("Redirect accepted")
            } catch (_: IllegalStateException) {
            }

            // Shorter stream than declared sizeBytes must fail locally
            try {
                SignedAttachmentUploader(OkHttpClient()).upload(env, "/api/attachments/upload/a.b", spec, { ByteArrayInputStream("short".toByteArray()) }, {}, { true })
                fail("Truncated upload accepted")
            } catch (_: IllegalStateException) {
            }

            // Stale context cancels before sending
            try {
                SignedAttachmentUploader(OkHttpClient()).upload(env, "/api/attachments/upload/a.b", spec, { ByteArrayInputStream(payload) }, {}, { false })
                fail("Stale upload accepted")
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Test fun serializesUploadedAttachmentMatchingT3Contract() {
        val json = uploadedAttachmentJson(UploadedAttachment(OutgoingAttachmentKind.Image, "att_1", "photo.png", "image/png", 4096L))
        assertEquals("image", json["type"]?.jsonPrimitive?.content)
        assertEquals("att_1", json["id"]?.jsonPrimitive?.content)
        assertEquals("photo.png", json["name"]?.jsonPrimitive?.content)
        assertEquals("image/png", json["mimeType"]?.jsonPrimitive?.content)
        assertEquals("4096", json["sizeBytes"]?.jsonPrimitive?.content)
    }
}
