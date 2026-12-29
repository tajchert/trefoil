package com.tajchert.trefoil.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performFirstLinkClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ThreadLinksTest {
    @get:Rule val compose = createComposeRule()

    private val external = mutableListOf<String>()
    private val opened = mutableListOf<ThreadLink>()

    private fun show(markdown: String, threads: Boolean = true) = compose.setContent {
        val platform = object : UriHandler { override fun openUri(uri: String) { external += uri } }
        CompositionLocalProvider(LocalUriHandler provides platform, LocalThreadLinks provides if (threads) ({ link -> opened += link }) else null) {
            TrefoilTheme { MarkdownContent(markdown) }
        }
    }

    private fun linkCount(text: String): Int = compose.onNodeWithText(text).fetchSemanticsNode().config[SemanticsProperties.Text]
        .sumOf { it.getLinkAnnotations(0, it.length).size }

    @Test fun titledAngleAndBareLinksOpenInTheApp() {
        show("[Other work](t3-thread://v1/a)\n\n<t3-thread://v2/e/b>\n\nSee https://app.t3.codes/threads/e/c.")
        compose.onNodeWithText("Other work").performFirstLinkClick()
        compose.onNodeWithText("t3-thread://v2/e/b").performFirstLinkClick()
        compose.onNodeWithText("See https", substring = true).performFirstLinkClick()
        assertEquals(listOf(ThreadLink(null, "a"), ThreadLink("e", "b"), ThreadLink("e", "c", hosted = true)), opened)
        assertEquals(emptyList<String>(), external)
    }

    @Test fun codeIsNotALink() {
        show("Run `t3-thread://v1/a` now")
        assertEquals(0, linkCount("Run t3-thread://v1/a now"))
    }

    @Test fun withoutAnAppHandlerAThreadLinkIsTextAndAHostedOneIsAWebLink() {
        show("[Other](t3-thread://v1/a) t3-thread://v1/b\n\n[Web](https://app.t3.codes/threads/e/c)", threads = false)
        assertEquals(0, linkCount("Other t3-thread://v1/b"))
        compose.onNodeWithText("Web").performFirstLinkClick()
        assertEquals(listOf("https://app.t3.codes/threads/e/c"), external)
    }

    @Test fun readsAllThreeForms() {
        assertEquals(ThreadLink(null, "t-1"), parseThreadLink("t3-thread://v1/t-1"))
        assertEquals(ThreadLink("env-1", "a/b"), parseThreadLink("t3-thread://v2/env-1/a/b"))
        assertEquals(ThreadLink("env-1", "t:1", hosted = true), parseThreadLink("https://app.t3.codes/threads/env-1/t%3A1"))
        assertEquals(listOf("t%3A1", "t:1"), parseThreadLink("t3-thread://v1/t%3A1")!!.threadIds)
        assertEquals(listOf("a%zz"), parseThreadLink("t3-thread://v1/a%zz")!!.threadIds)
        assertEquals(listOf("a%2541"), listOf(ThreadLink("e", "a%2541", hosted = true).threadIds.single()))
    }

    @Test fun rejectsEverythingElse() {
        listOf(
            "t3-thread://v1/", "t3-thread://v1/  ", "t3-thread://v2/env-1", "t3-thread://v2//t", "t3-thread://v3/t",
            "T3-THREAD://v1/t", "intent://v1/t",
            "https://app.t3.codes/threads/env-1", "https://app.t3.codes/threads/env-1/t/extra", "https://app.t3.codes/threads/env-1/t?x=1",
            "https://app.t3.codes/threads/env-1/t#x", "https://app.t3.codes/threads/env-1/t.", "https://app.t3.codes.evil.test/threads/e/t",
            "https://evil.test/threads/e/t", "http://app.t3.codes/threads/e/t",
        ).forEach { assertNull(it, parseThreadLink(it)) }
    }
}
