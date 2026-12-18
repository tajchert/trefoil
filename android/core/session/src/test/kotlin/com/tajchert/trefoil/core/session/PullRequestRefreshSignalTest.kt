package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.PullRequestKey
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PullRequestRefreshSignalTest {
    private fun decode(value: String) = PullRequestRefreshSignal.decode(Json.parseToJsonElement(value))
    private val key = PullRequestKey("project-1", "github.com", "acme/widgets", 7)

    @Test fun subscriptionAsksForScopedSignals() {
        assertEquals(JsonPrimitive(true), PULL_REQUEST_REFRESHES_INPUT["scoped"])
    }

    @Test fun decodesBareRevisionsAndScopedObjects() {
        assertEquals(PullRequestRefreshSignal(3), decode("3"))
        val scoped = decode("""{"revision":5,"streamId":"s1","reason":"webhook","extra":1,
            "scope":{"projectIds":["project-1"],"repositories":[{"host":"github.com","repository":"acme/widgets"}],
              "reference":{"host":"github.com","repository":"acme/widgets","number":7}}}""")!!
        assertEquals(5L, scoped.revision)
        assertEquals("s1", scoped.streamId)
        assertEquals("webhook", scoped.reason)
        assertTrue(scoped.matches(key))
        assertNull(decode("\"3\""))
        assertNull(decode("-1"))
        assertNull(decode("""{"streamId":"s1"}"""))
        assertNull(decode("null"))
    }

    @Test fun scopesMatchLikeUpstream() {
        assertTrue(decode("4")!!.matches(key))
        assertTrue(decode("""{"revision":1}""")!!.matches(key))
        assertTrue(decode("""{"revision":1,"scope":{"projectId":"project-1"}}""")!!.matches(key))
        // No resolved serving project: another project's refresh still reaches a same-host PR, but not another host's.
        assertTrue(decode("""{"revision":1,"scope":{"projectId":"project-2"}}""")!!.matches(key))
        assertFalse(decode("""{"revision":1,"scope":{"projectId":"project-2","repositories":[{"host":"gitlab.com","repository":"x/y"}]}}""")!!.matches(key))
        // Upstream: a repositories-only scope that names other repositories still falls through to a match.
        assertTrue(decode("""{"revision":1,"scope":{"repositories":[{"host":"github.com","repository":"acme/other"}]}}""")!!.matches(key))
        assertFalse(decode("""{"revision":1,"scope":{"projectIds":["project-9"],"repositories":[{"host":"github.com","repository":"acme/other"}],"reference":{"repository":"acme/other","number":7}}}""")!!.matches(key))
        assertTrue(decode("""{"revision":1,"scope":{"repositories":[{"host":"GitHub.com","repository":"Acme/Widgets"}]}}""")!!.matches(key))
        assertFalse(decode("""{"revision":1,"scope":{"reference":{"host":"github.com","repository":"acme/widgets","number":8}}}""")!!.matches(key))
    }

    @Test fun sshAliasHostsMatchTheirWebHostLikeUpstreamCanonicalRepositoryKey() {
        val gitlab = PullRequestKey("project-1", "altssh.gitlab.com", "group/app", 3)
        assertTrue(decode("""{"revision":1,"scope":{"reference":{"host":"gitlab.com","repository":"group/app","number":3}}}""")!!.matches(gitlab))
        val bitbucket = PullRequestKey("project-1", "bitbucket.org", "team/repo", 5)
        assertTrue(decode("""{"revision":1,"scope":{"projectId":"project-2","repositories":[{"host":"ssh.bitbucket.org","repository":"team/repo"}]}}""")!!.matches(bitbucket))
        assertTrue(decode("""{"revision":1,"scope":{"reference":{"host":"altssh.bitbucket.org","repository":"team/repo","number":5}}}""")!!.matches(bitbucket))
        assertFalse(decode("""{"revision":1,"scope":{"reference":{"host":"github.com","repository":"team/repo","number":5}}}""")!!.matches(bitbucket))
    }

    @Test fun gapsAndNewStreamsMeanMissedSignals() {
        val first = PullRequestRefreshSignal(1, "s1")
        assertFalse(first.missedSince(null))
        assertTrue(PullRequestRefreshSignal(4, "s1").missedSince(null))
        assertFalse(PullRequestRefreshSignal(2, "s1").missedSince(first))
        assertTrue(PullRequestRefreshSignal(3, "s1").missedSince(first))
        assertTrue(PullRequestRefreshSignal(2, "s2").missedSince(first))
        assertTrue(first.replays(first))
        assertFalse(PullRequestRefreshSignal(2, "s1").replays(first))
    }
}
