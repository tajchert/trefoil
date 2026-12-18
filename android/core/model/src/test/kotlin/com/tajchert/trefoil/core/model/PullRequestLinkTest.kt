package com.tajchert.trefoil.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PullRequestLinkTest {
    @Test fun githubLinksWithTabsQueriesAndFragments() {
        assertEquals(PrLink("github.com", "octo/alpha", 12), parsePullRequestUrl("https://github.com/octo/alpha/pull/12"))
        assertEquals(PrLink("github.com", "octo/alpha", 12), parsePullRequestUrl("  https://GitHub.com/octo/alpha/pull/12/files?diff=split#r1  "))
        assertEquals(PrLink("github.com", "octo/alpha", 12), parsePullRequestUrl("http://github.com:80/octo/alpha/pull/12/"))
    }

    @Test fun gitlabKeepsSubgroupsAndSelfHostedPorts() {
        assertEquals(PrLink("gitlab.com", "grp/sub/repo", 7), parsePullRequestUrl("https://gitlab.com/grp/sub/repo/-/merge_requests/7"))
        assertEquals(PrLink("git.example.test:8443", "grp/repo", 7), parsePullRequestUrl("https://git.example.test:8443/grp/repo/-/merge_requests/7/diffs"))
    }

    @Test fun bitbucketAndForgejoPaths() {
        assertEquals(PrLink("bitbucket.org", "ws/repo", 3), parsePullRequestUrl("https://bitbucket.org/ws/repo/pull-requests/3"))
        assertEquals(PrLink("codeberg.org", "o/r", 4), parsePullRequestUrl("https://codeberg.org/o/r/pulls/4"))
    }

    @Test fun anythingElseIsNotALink() {
        for (text in listOf(
            "", "fix the widget", "#12", "12", "ftp://github.com/o/r/pull/1", "https://github.com/o/r/issues/1",
            "https://github.com/o/r/pull/0", "https://github.com/o/r/pull/abc", "https://github.com/o/pull/3", "https://github.com/a/b/c/pull/3",
            "https://github.com/o/r/pull/1 extra", "javascript:alert(1)", "https://",
        )) assertNull(text, parsePullRequestUrl(text))
    }

    @Test fun lookAlikeAuthoritiesOddDigitsAndDotSegmentsAreRejected() {
        for (text in listOf(
            "https://github.com@evil.example/o/r/pull/1", "https://user:pw@github.com/o/r/pull/1",
            "https://github.com/o/r/pull/+5", "https://github.com/o/r/pull/-5", "https://github.com/o/r/pull/\u0665",
            "https://github.com/o/../pull/1", "https://github.com/o/r/pull/1/..", "https://github.com/o/%2e%2e/pull/1",
            "https://gitlab.com/g/./r/-/merge_requests/1",
        )) assertNull(text, parsePullRequestUrl(text))
    }
}
