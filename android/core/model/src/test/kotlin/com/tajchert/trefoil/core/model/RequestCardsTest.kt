package com.tajchert.trefoil.core.model

import org.junit.Assert.*
import org.junit.Test

/** Secret and feedback request rules (T3 `secretRequest.ts`, `feedbackRequest.ts`). */
class RequestCardsTest {
    private fun secret(reason: String = "", url: String? = null, fields: List<SecretRequestField>? = null, toFile: Boolean = false,
                       status: SecretRequestStatus = SecretRequestStatus.Pending, inherited: Boolean = false) =
        SecretRequest("i", "t", status, "Example API key", reason, url, fields = fields, toFile = toFile, inherited = inherited)

    private val login = listOf(
        SecretRequestField("user", "Email", "you@example.com", secret = false),
        SecretRequestField("password", "Password"),
        SecretRequestField("otp", "Backup code", optional = true),
    )

    @Test fun aRequestWithoutFieldsAsksForOneMaskedValue() {
        assertEquals(listOf(SecretRequestInput("", "Example API key", "Paste the secret", secret = true, optional = false)), secret().inputs())
        assertEquals("sk-…", secret().copy(placeholder = "sk-…").inputs().single().placeholder)
        val answer = secret().saveAnswer { " fake-value \n" } as SecretRequestAnswer.SaveValue
        assertEquals("fake-value", answer.secret)
        assertNull(secret().saveAnswer { "  " })
        assertEquals("JavaScript trims the byte order mark too", "x", (secret().saveAnswer { "\uFEFFx" } as SecretRequestAnswer.SaveValue).secret)
    }

    @Test fun edgeWhitespaceIsWhatJavaScriptTrims() {
        val spaces = "\t\n\u000B\u000C\r \u00A0\u1680\u2000\u2007\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF"
        for (space in spaces) {
            val name = "U+%04X".format(space.code)
            assertNull(name, secret().saveAnswer { "$space$space" })
            assertNull(name, secret(fields = login.map { it.copy(optional = true) }).saveAnswer { "$space" })
            assertEquals(name, "a${space}b", (secret().saveAnswer { "${space}a${space}b$space" } as SecretRequestAnswer.SaveValue).secret)
        }
        assertEquals("Not whitespace in JavaScript", "\u200Bx", (secret().saveAnswer { "\u200Bx" } as SecretRequestAnswer.SaveValue).secret)
    }

    @Test fun fieldsNeedEveryRequiredValueAndLeaveEmptyOptionalOnesOut() {
        val request = secret(fields = login)
        assertEquals(listOf("Email", "Password", "Backup code (optional)"), request.inputs().map { it.label })
        assertEquals(listOf(false, true, true), request.inputs().map { it.secret })
        val typed = mutableMapOf("user" to "me@example.com")
        assertNull(request.saveAnswer { typed[it].orEmpty() })
        typed["password"] = "fake-password"
        assertEquals(mapOf("user" to "me@example.com", "password" to "fake-password"), (request.saveAnswer { typed[it].orEmpty() } as SecretRequestAnswer.SaveFields).values)
        typed["otp"] = "0000"
        assertEquals(setOf("user", "password", "otp"), (request.saveAnswer { typed[it].orEmpty() } as SecretRequestAnswer.SaveFields).values.keys)
        val allOptional = secret(fields = login.map { it.copy(optional = true) })
        assertNull("At least one value", allOptional.saveAnswer { "" })
    }

    @Test fun answersNeverPrintWhatWasTyped() {
        val answers = listOf(SecretRequestAnswer.SaveValue("fake-value"), SecretRequestAnswer.SaveFields(mapOf("password" to "fake-value")))
        for (answer in answers) {
            assertFalse("$answer".contains("fake-value"))
            assertFalse("${listOf(answer)} ${answer to 1}".contains("fake-value"))
        }
    }

    @Test fun statusesReadOnOneLine() {
        assertEquals(RequestCardDisplay.Pending, secret().display())
        assertTrue(secret(inherited = true).display() is RequestCardDisplay.PendingElsewhere)
        assertEquals(RequestCardDisplay.Answered(true, "Saved securely and kept private"), secret(status = SecretRequestStatus.Saved).display())
        assertEquals(RequestCardDisplay.Answered(false, "Declined"), secret(status = SecretRequestStatus.Declined, inherited = true).display())
        assertEquals(RequestCardDisplay.Answered(false, "Request ended"), secret(status = SecretRequestStatus.Cancelled).display())
    }

    @Test fun aFileRequestNeverPromisesToHideTheValue() {
        assertEquals("Hidden from agent", secret().privacyLabel)
        assertEquals("Agent access for 24h", secret(toFile = true).privacyLabel)
        assertTrue(secret(toFile = true).privacyNote.contains("a private file"))
        assertTrue(secret(toFile = true, fields = login).privacyNote.contains("private files"))
    }

    @Test fun onlyWebPagesOpen() {
        assertEquals(SecretRequestLink("https://example.com/keys?x=1#new", "example.com"), secret(url = "https://EXAMPLE.com/keys?x=1#new").link())
        assertEquals("example.com:8443", secret(url = "https://example.com:8443").link()?.host)
        assertEquals("example.com", secret(url = "http://example.com:80/").link()?.host)
        for (bad in listOf("javascript:alert(1)", "intent://example.com#Intent;end", "file:///etc/hosts", "https://", "https:///x", "example.com", "https://exa mple.com", "https://example.com\\@evil.example"))
            assertNull(bad, secret(url = bad).link())
        assertNull("A bad page is not replaced by one from the reason", secret(reason = "See https://example.com", url = "javascript:x").link())
    }

    @Test fun theButtonNamesTheRealHostNotTheUserInfo() {
        assertEquals("evil.example", secret(url = "https://example.com@evil.example/").link()?.host)
    }

    @Test fun aReasonLinkCountsOnlyWhenItIsTheOnlyOne() {
        fun host(reason: String) = secret(reason = reason).link()?.href
        assertEquals("https://example.com/keys", host("Create one at https://example.com/keys."))
        assertEquals("https://example.com/keys", host("Create one (https://example.com/keys), then paste it"))
        assertEquals("https://example.com/a_(b)", host("[docs](https://example.com/a_(b))"))
        assertEquals("https://example.com/keys", host("Go to **https://example.com/keys**"))
        assertEquals("https://example.com/keys", host("`https://example.com/keys` or <https://example.com/keys>"))
        assertNull(host("https://example.com/a or https://example.com/b"))
        assertNull(host("No page"))
    }

    private val outline = FeedbackTrace(3, truncated = false, listOf(FeedbackTraceEntry(2, "user", length = 1), FeedbackTraceEntry(3, "tool", "shell", "failed", 1_500)))
    private val withText = FeedbackTrace(3, truncated = true, listOf(FeedbackTraceEntry(2, "user", length = 5, text = "Hello"), FeedbackTraceEntry(3, "tool", "shell", "ok", 12_400)))
    private val report = FeedbackRequest("f", "t", FeedbackRequestStatus.Pending, FeedbackPreview("missing_capability", "Tool", "Works", "Fails", "", outline), withText)

    @Test fun theReportShowsWhatASendSends() {
        assertEquals(listOf("Kind" to "Missing capability", "About" to "Tool", "Expected" to "Works", "Happened" to "Fails"), report.preview.fields())
        assertEquals(outline, report.preview(false).trace)
        assertEquals(withText, report.preview(true).trace)
        assertEquals("Nothing to include", outline, report.copy(conversationTrace = null).preview(true).trace)
        assertEquals("brand_new", report.preview.copy(kind = "brand_new").fields().first().second)
    }

    @Test fun outlinesSayHowMuchTextGoesAlong() {
        assertEquals(listOf("Turn 2 · You · 1 character" to null, "Turn 3 · shell · failed · 1.5 s" to null), outline.lines())
        assertEquals(listOf("Turn 2 · You · 5 characters" to "Hello", "Turn 3 · shell · ok · 12 s" to null), withText.lines())
        assertEquals("Outline of 3 recent turns, no message text", outline.summary())
        assertEquals("Outline of 3 recent turns, message text of the last 2 turns, shortened to fit", withText.summary())
        assertEquals("Adds the text of your messages and the agent's replies in the last 2 turns.", withText.conversationHint())
    }

    @Test fun feedbackStatusesReadOnOneLine() {
        assertEquals(RequestCardDisplay.Pending, report.display())
        assertEquals(RequestCardDisplay.Answered(true, "Sent"), report.copy(status = FeedbackRequestStatus.Sent).display())
        assertEquals(RequestCardDisplay.Answered(false, "Not sent"), report.copy(status = FeedbackRequestStatus.Declined).display())
        assertEquals(RequestCardDisplay.Answered(false, "Closed without sending"), report.copy(status = FeedbackRequestStatus.Cancelled).display())
        assertTrue(report.copy(inherited = true).display() is RequestCardDisplay.PendingElsewhere)
    }
}
