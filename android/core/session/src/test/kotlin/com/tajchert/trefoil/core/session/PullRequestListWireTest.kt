package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** `pullRequests.list` / `pullRequests.artifacts` wire shapes and the merge-queue decode (protocol/PULL_REQUEST_LIST.md). */
class PullRequestListWireTest {
    private fun fixture(name: String): JsonElement {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/$name").isFile) dir = dir.parentFile
        return Json.parseToJsonElement(File(dir ?: error("Fixture $name not found"), "protocol/fixtures/$name").readText())
    }
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun failureOf(block: () -> Unit): PrBrowseFailure =
        (runCatching(block).exceptionOrNull() as? PullRequestBrowseException ?: error("expected a PullRequestBrowseException")).failure

    @Test fun listPayloadCarriesFiltersCursorsAndClampsTheLimit() {
        val payload = prListPayload(
            PrListQuery(PrListState.Merged, PrInvolvement.Reviewing, projectId = "p1", search = "  " + "x".repeat(300) + " "),
            mapOf("github.com/o/r" to "c1"), limit = 9999,
        )
        assertEquals("merged", payload["state"]!!.jsonPrimitive.content)
        assertEquals("reviewing", payload["involvement"]!!.jsonPrimitive.content)
        assertEquals("p1", payload["projectId"]!!.jsonPrimitive.content)
        assertEquals(500, payload["limit"]!!.jsonPrimitive.int)
        assertEquals("c1", payload["cursors"]!!.jsonObject["github.com/o/r"]!!.jsonPrimitive.content)
        assertEquals(200, payload["query"]!!.jsonPrimitive.content.length)
        assertFalse(prListPayload(PrListQuery(), null, 50).containsKey("query"))
        assertFalse(prListPayload(PrListQuery(), emptyMap(), 50).containsKey("cursors"))
        assertFalse(prListPayload(PrListQuery(search = "   "), null, 50).containsKey("query"))
    }

    @Test fun listFixtureKeepsReadableEntriesNewestFirstAndProjectErrors() {
        val page = decodePrListPage(fixture("pull-request-list.json"))
        assertEquals(listOf(3, 12), page.entries.map { it.key.number })
        val first = page.entries.last()
        assertEquals(PullRequestKey("project-alpha", "github.com", "octo/alpha", 12), first.key)
        assertEquals("Octo Dev", first.author?.name)
        assertEquals(listOf("bug", "ui"), first.labels)
        assertEquals(PrReviewDecision.ReviewRequired, first.reviewDecision)
        assertEquals(PrChecksState.Passing, first.checksState)
        assertTrue(first.viewerReviewRequested)
        assertEquals(PrState.Merged, page.entries.first().state)
        assertNull(page.entries.first().author)
        assertTrue(page.entries.first().isDraft)
        assertEquals(listOf("project-gamma"), page.errors.map { it.projectId })
        assertTrue(page.truncated)
        assertTrue(page.hasMore)
        assertEquals(mapOf("github.com/octo/alpha" to "cursor-1", "github.com/octo/beta" to "cursor-2"), page.nextCursors)
        assertEquals(listOf("github.com", "git.example.test"), page.providers.map { it.host })
        assertEquals(listOf("project-alpha", "project-beta"), page.providers.first().projectIds)
    }

    @Test fun snapshotCarriesTheListRowIntoThePanel() {
        val snapshot = decodePrListPage(fixture("pull-request-list.json")).entries.last().snapshot()
        assertEquals("Fix the widget", snapshot.title)
        assertEquals("fix/widget", snapshot.headRef)
        assertEquals(PrMergeability.Mergeable, snapshot.mergeability)
    }

    @Test fun unreadableReplyIsATypedFailureAndAbsentPartsAreEmpty() {
        assertEquals(PrBrowseFailure.Unavailable, failureOf { decodePrListPage(JsonPrimitive("nope")) })
        val page = decodePrListPage(json("""{"entries":[]}"""))
        assertTrue(page.entries.isEmpty() && page.providers.isEmpty() && page.errors.isEmpty())
        assertFalse(page.truncated)
        assertFalse(page.hasMore)
    }

    @Test fun artifactsFixtureKeepsExpandableAndExternalItems() {
        val page = decodePrArtifactsPage(fixture("pull-request-artifacts.json"))
        assertEquals(listOf(7, 8, 9), page.items.map { it.number })
        assertEquals(listOf(true, true, false), page.items.map { it.isExpandable })
        assertEquals("2026-12-11T09:00:00.000Z", page.items[1].htmlUpdatedAt)
        assertEquals("# Coverage\n\n82%", page.items[0].markdown)
        assertTrue(page.hasNextPage)
        assertEquals("Artifact 5", decodePrArtifactsPage(json("""{"items":[{"number":5,"name":"","author":null,"commitSha":null,"markdown":null}],"hasNextPage":false}""")).items.single().name)
    }

    @Test fun artifactsPayloadAddsPageHeadShaAndTheHtmlRequest() {
        val key = PullRequestKey("p1", "github.com", "o/r", 4)
        val page = prArtifactsPayload(key, 0, "abc")
        assertEquals(1, page["page"]!!.jsonPrimitive.int)
        assertEquals("abc", page["headSha"]!!.jsonPrimitive.content)
        assertEquals(4, page["number"]!!.jsonPrimitive.int)
        val html = prArtifactsPayload(key, 1, null, 8 to "t1")
        assertEquals(8, html["html"]!!.jsonObject["number"]!!.jsonPrimitive.int)
        assertEquals("t1", html["html"]!!.jsonObject["updatedAt"]!!.jsonPrimitive.content)
        assertFalse(html.containsKey("headSha"))
        assertEquals("<p>x</p>", decodePrHtmlArtifact(json("""{"items":[],"hasNextPage":false,"html":"<p>x</p>"}""")))
        assertEquals(PrBrowseFailure.NotFound, failureOf { decodePrHtmlArtifact(json("""{"items":[],"hasNextPage":false}""")) })
    }

    @Test fun mergeQueueDecodesKnownStatesOnly() {
        assertEquals(PrMergeQueue(PrMergeQueueState.AwaitingChecks, 2), decodeMergeQueue(json("""{"state":"awaiting-checks","position":2}""")))
        assertEquals(PrMergeQueue(PrMergeQueueState.Queued, 0), decodeMergeQueue(json("""{"state":"queued"}""")))
        assertNull(decodeMergeQueue(json("""{"state":"future-state","position":1}""")))
        assertNull(decodeMergeQueue(JsonNull))
        assertNull(decodeMergeQueue(null))
    }

    @Test fun detailReadsMergeQueueAndArtifactsCapability() {
        val detail = decodePullRequestDetail(
            json("""{"state":"open","title":"t","url":"u","capabilities":{"artifacts":true},"mergeQueue":{"state":"locked","position":1}}"""), null,
        )!!
        assertTrue(detail.artifactsSupported)
        assertEquals(PrMergeQueue(PrMergeQueueState.Locked, 1), detail.mergeQueue)
        val plain = decodePullRequestDetail(json("""{"state":"open","title":"t","url":"u"}"""), null)!!
        assertFalse(plain.artifactsSupported)
        assertNull(plain.mergeQueue)
    }

    @Test fun detailReadsWhetherUnresolvedThreadsBlockMerge() {
        fun flag(field: String) = decodePullRequestDetail(json("""{"state":"open","title":"t","url":"u"$field}"""), null)!!.unresolvedThreadsBlockMerge
        assertTrue(flag(""","unresolvedThreadsBlockMerge":true"""))
        assertFalse(flag(""","unresolvedThreadsBlockMerge":false"""))
        assertFalse(flag(""))
    }

    @Test fun linkResolvesToAProjectOnTheHostCaseInsensitivelyWithOrWithoutPort() {
        val page = decodePrListPage(fixture("pull-request-list.json"))
        assertEquals(PullRequestKey("project-alpha", "GitHub.com", "x/y", 9), resolvePrLink(page, PrLink("GitHub.com", "x/y", 9)))
        // No project ids on the provider: an entry on that host lends its project.
        val noIds = page.copy(providers = page.providers.map { it.copy(projectIds = emptyList()) })
        assertEquals("project-beta", resolvePrLink(noIds, PrLink("github.com:443", "x/y", 9)).projectId)
        assertEquals(PrBrowseFailure.NoProject, failureOf { resolvePrLink(page, PrLink("gitlab.example.test", "g/r", 1)) })
    }

    @Test fun theLinkLookupListsEveryStateOfThePastedHost() {
        val payload = prLinkPayload(PrLink("github.com", "o/r", 3))
        assertEquals("github.com", payload["host"]!!.jsonPrimitive.content)
        assertEquals("all", payload["state"]!!.jsonPrimitive.content)
        assertEquals(1, payload["limit"]!!.jsonPrimitive.int)
        assertFalse(payload.containsKey("query"))
    }

    @Test fun aPlainGithubProjectIsFoundByItsEntriesPreferringThePastedRepository() {
        // github.com providers carry no `projectIds`.
        val page = decodePrListPage(json("""{"providers":[{"host":"github.com","configured":true}],"entries":[
            {"projectId":"p-other","host":"github.com","repository":"o/other","number":1,"title":"a","state":"merged","updatedAt":"2026-02-02T00:00:00Z"},
            {"projectId":"p-mine","host":"github.com","repository":"o/mine","number":2,"title":"b","state":"closed","updatedAt":"2026-01-01T00:00:00Z"}]}"""))
        assertEquals("p-mine", resolvePrLink(page, PrLink("github.com", "O/Mine", 9)).projectId)
        assertEquals("p-other", resolvePrLink(page, PrLink("github.com", "o/unknown", 9)).projectId)
    }

    @Test fun aProjectThatFailedToListStillLendsItselfWhenTheListIsOfTheHostOnly() {
        val failed = """"errors":[{"projectId":"p1","projectTitle":"App","message":"rate limited"}]"""
        val hostOnly = decodePrListPage(json("""{"providers":[{"host":"github.com"}],"entries":[],$failed}"""))
        assertEquals("p1", resolvePrLink(hostOnly, PrLink("github.com", "o/r", 1)).projectId)
        // A server that ignored `host`: the error may belong to another host.
        val mixed = decodePrListPage(json("""{"providers":[{"host":"github.com"},{"host":"gitlab.com"}],"entries":[],$failed}"""))
        val refused = runCatching { resolvePrLink(mixed, PrLink("github.com", "o/r", 1)) }.exceptionOrNull() as PullRequestBrowseException
        assertEquals(PrBrowseFailure.NoProject, refused.failure)
        assertEquals(mixed, refused.listResult)
    }

    @Test fun aRejectedListKeepsItsPartialResultOutOfTheMessage() {
        val refused = prBrowseRejection(PrRpcFailure(PR_LIST_TAG, json("""{"_tag":"PullRequestUnavailableError","reason":"cli-unauthenticated","listResult":{
            "providers":[{"host":"github.com","configured":false,"detail":"Run gh auth login"}],"entries":[],
            "errors":[{"projectId":"p1","projectTitle":"App","message":"o/secret could not be read"}]}}""")))
        assertEquals("Run gh auth login", refused.listResult?.providers?.single()?.detail)
        assertEquals(listOf("p1"), refused.listResult?.errors?.map { it.projectId })
        assertFalse(refused.message!!.contains("gh auth") || refused.message!!.contains("secret"))
        assertNull(prBrowseRejection(PrRpcFailure(PR_LIST_TAG, json("""{"_tag":"PullRequestUnavailableError","reason":"cli-missing"}"""))).listResult)
    }

    @Test fun oversizedArtifactTextIsCutAtDecode() {
        val long = "x".repeat(PR_ARTIFACT_MARKDOWN_LIMIT + 50)
        val items = decodePrArtifactsPage(json("""{"items":[{"number":1,"name":"big","markdown":"$long"},{"number":2,"name":"small","markdown":"ok"}]}""")).items
        assertEquals(PR_ARTIFACT_MARKDOWN_LIMIT, items[0].markdown!!.length)
        assertTrue(items[0].markdownTruncated)
        assertFalse(items[1].markdownTruncated)
        // One character past the shown limit stays, so the reader can say the source was cut.
        val html = "y".repeat(PR_ARTIFACT_SOURCE_LIMIT * 3)
        assertEquals(PR_ARTIFACT_SOURCE_LIMIT + 1, decodePrHtmlArtifact(json("""{"html":"$html"}""")).length)
    }

    @Test fun rejectionsMapToFriendlyTypedFailuresWithoutHostText() {
        fun rejection(body: String) = prBrowseRejection(PrRpcFailure("pullRequests.list", json(body)))
        assertEquals(PrBrowseFailure.Unavailable, rejection("""{"_tag":"PullRequestUnavailableError","reason":"cli-missing","message":"/Users/x/secret"}""").failure)
        assertEquals(PrBrowseFailure.NotFound, rejection("""{"_tag":"PullRequestOperationError","reason":"not-found"}""").failure)
        assertEquals(PrBrowseFailure.Rejected, rejection("""{"_tag":"PullRequestOperationError","detail":"This host does not support pull request artifacts."}""").failure)
        assertEquals(PrBrowseFailure.Rejected, rejection("""{"_tag":"EnvironmentAuthorizationError"}""").failure)
        assertFalse(rejection("""{"_tag":"PullRequestOperationError","detail":"repo octo/alpha"}""").message!!.contains("octo"))
    }

    private class FakeTransport(val live: Boolean = true, val reply: () -> JsonElement) : PullRequestTransport {
        val requests = mutableListOf<Pair<String, JsonObject>>()
        override fun isLive() = live
        override suspend fun request(tag: String, payload: JsonObject): JsonElement { requests += tag to payload; return reply() }
        override fun refreshes(): Flow<PullRequestRefreshSignal> = emptyFlow()
        override suspend fun postDiff(body: JsonObject): JsonObject = error("unused")
    }

    @Test fun readsNeverSendWhileNotLiveAndMapEveryFailureToATypedOne() = runBlocking<Unit> {
        val offline = FakeTransport(live = false) { JsonObject(emptyMap()) }
        assertEquals(PrBrowseFailure.Offline, (runCatching { prBrowseRead(offline, PR_LIST_TAG, JsonObject(emptyMap())) }.exceptionOrNull() as PullRequestBrowseException).failure)
        assertTrue(offline.requests.isEmpty())
        val notSent = FakeTransport { throw PrRequestNotSent() }
        assertEquals(PrBrowseFailure.Offline, (runCatching { prBrowseRead(notSent, PR_LIST_TAG, JsonObject(emptyMap())) }.exceptionOrNull() as PullRequestBrowseException).failure)
        val timeout = FakeTransport { throw UncertainOutcomeException("timeout") }
        assertEquals(PrBrowseFailure.Unanswered, (runCatching { prBrowseRead(timeout, PR_LIST_TAG, JsonObject(emptyMap())) }.exceptionOrNull() as PullRequestBrowseException).failure)
        assertEquals(1, timeout.requests.size)
        val ok = FakeTransport { json("""{"entries":[]}""") }
        assertEquals(1, prBrowseRead(ok, PR_LIST_TAG, prListPayload(PrListQuery(), null, 10)).let { ok.requests.size })
    }
}
