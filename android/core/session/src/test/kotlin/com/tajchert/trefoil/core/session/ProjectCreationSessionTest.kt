package com.tajchert.trefoil.core.session

import com.tajchert.trefoil.core.model.*
import com.tajchert.trefoil.core.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Add project: wire parsing (Option encoding fixture), config gates, writes sent once, clone stream. */
class ProjectCreationSessionTest {
    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun fixture(): JsonObject {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "protocol/fixtures/add-project.json").isFile) dir = dir.parentFile
        return Json.parseToJsonElement(File(dir ?: error("Fixture not found"), "protocol/fixtures/add-project.json").readText()).jsonObject
    }

    @Test fun optionFieldsDecodeInEffectAndPlainForms() {
        assertEquals("v", json("""{"x":{"_tag":"Some","value":"v"}}""")["x"].optionText())
        assertNull(json("""{"x":{"_tag":"None"}}""")["x"].optionText())
        assertEquals("Older encodings with _id read too", "v", json("""{"x":{"_id":"Option","_tag":"Some","value":"v"}}""")["x"].optionText())
        assertEquals("v", json("""{"x":" v "}""")["x"].optionText())
        assertNull(json("""{"x":null}""")["x"].optionText())
        assertNull(json("{}")["x"].optionText())
        assertNull(json("""{"x":{"_tag":"Some","value":"  "}}""")["x"].optionText())
        assertNull(json("""{"x":3}""")["x"].optionText())
    }

    @Test fun discoveryFixtureParsesWithReadiness() {
        val providers = sourceControlProviders(fixture().getValue("discoverSourceControl"))
        assertEquals(listOf("github", "gitlab", "bitbucket"), providers.map { it.kind })
        val github = providers[0]
        assertEquals(ProviderAuth.Authenticated, github.auth)
        assertEquals("octo", github.account); assertEquals("github.com", github.host)
        assertTrue(github.ready); assertNull(github.readinessMessage); assertEquals("owner/repo", github.hint)
        val gitlab = providers[1]
        assertEquals(ProviderAuth.Unauthenticated, gitlab.auth)
        assertFalse(gitlab.ready); assertEquals("Run glab auth login.", gitlab.readinessMessage); assertEquals("group/project", gitlab.hint)
        val bitbucket = providers[2]
        assertFalse(bitbucket.available); assertFalse(bitbucket.ready)
        assertEquals("Bitbucket needs an API token.", bitbucket.readinessMessage); assertEquals("repository", bitbucket.hint)
        assertTrue(sourceControlProviders(json("{}")).isEmpty())
        assertTrue("Rows without a kind are skipped", sourceControlProviders(json("""{"sourceControlProviders":[{"label":"X"},3]}""")).isEmpty())
    }

    @Test fun readRepliesParse() {
        val f = fixture()
        assertEquals(RepositoryInfo("github", "octo/demo", "https://github.com/octo/demo.git", "git@github.com:octo/demo.git"), repositoryInfo(f["lookupRepository"]))
        assertNull(repositoryInfo(json("""{"provider":"github"}""")))
        val spaced = browseResult(json("""{"parentPath":"/srv","entries":[{"name":"demo ","fullPath":"/srv/demo "}]}"""), "/srv/")
        assertEquals("demo " to "/srv/demo ", spaced.entries.single().let { it.name to it.fullPath })
        val browse = browseResult(f.getValue("browse"), "~/code")
        assertEquals("/home/dev/code", browse.parentPath)
        assertEquals(listOf("alpha", "beta"), browse.entries.map { it.name })
        assertFalse(browse.pathMissing)
        assertEquals(BrowseResult("/home/dev/new", emptyList(), pathMissing = true), missingBrowseResult(f["browseMissing"]!!.jsonObject, "/home/dev/new/x"))
        assertNull(missingBrowseResult(json("""{"_tag":"FilesystemBrowseError","failure":"read_directory_failed"}"""), "/x"))
        assertNull(missingBrowseResult(json("""{"_tag":"EnvironmentAuthorizationError","pathMissing":true}"""), "/x"))
        assertEquals(CreatedProject("p-new", "/home/dev/projects/demo-app", "Author identity unknown"), createdProject(f.getValue("createNew")))
        assertNull(createdProject(json("""{"projectId":"p","workspaceRoot":"/w"}""")).commitError)
    }

    @Test fun cloneSnapshotsParse() {
        val clones = projectClones(fixture().getValue("projectClones"))
        assertEquals(setOf("p-clone", "p-failed"), clones.keys)
        val running = clones.getValue("p-clone")
        assertEquals(ClonePhase.Running, running.phase); assertEquals(CloneStage.Receiving, running.stage)
        assertEquals(42, running.percent); assertEquals("Receiving objects", running.detail); assertEquals(7L, running.sequence)
        assertEquals("octo/demo", running.repository?.nameWithOwner)
        val failed = clones.getValue("p-failed")
        assertEquals(ClonePhase.Failed, failed.phase); assertNull(failed.percent); assertNull(failed.repository)
        assertEquals("Permission denied (publickey).", failed.error); assertFalse(failed.stalled)
        assertTrue("An unknown phase is skipped", projectClones(JsonArray(listOf(json("""{"projectId":"p","phase":"paused"}""")))).isEmpty())
        assertTrue(projectClones(json("{}")).isEmpty())
    }

    @Test fun configReadsRootSettingsHostAndCapability() {
        val config = addProjectConfig(json("""{"newProjectsRoot":" /home/dev/projects ","environment":{"platform":{"os":"windows","arch":"x64"},"capabilities":{"projectCloneTracking":true}},
            "settings":{"addProjectBaseDirectory":"~/code","ghqCloneLayout":true,"offeredSourceControlProviders":{"gitlab":true,"github":false,"x":"true"}}}"""))
        assertEquals(AddProjectConfig("/home/dev/projects", "~/code", true, mapOf("gitlab" to true, "github" to false), windowsHost = true, cloneSupported = true), config)
        val bare = addProjectConfig(json("""{"newProjectsRoot":"","environment":{"platform":{"os":"darwin"},"capabilities":{"projectCloneTracking":"true"}}}"""))
        assertEquals(AddProjectConfig(null, "", false, emptyMap(), windowsHost = false, cloneSupported = false), bare)
        assertTrue(addProjectConfig(json("""{"environment":{"platform":{"os":"win32"}}}""")).windowsHost)
        assertNull("Older servers", config.newProjectDestination)
        val destination = addProjectConfig(json("""{"newProjectsRoot":"/data/projects","newProjectDestination":"/home/dev/code"}"""))
        assertEquals("/home/dev/code", destination.newProjectDestination); assertEquals("/data/projects", destination.newProjectsRoot)
    }

    @Test fun payloads() {
        assertEquals(json("""{"type":"project.create","commandId":"c","projectId":"p","title":"app","workspaceRoot":"/w/app","createWorkspaceRootIfMissing":true,"defaultModelSelection":null}"""),
            projectCreatePayload("c", "p", "app", "/w/app"))
        assertEquals(json("""{"type":"project.delete","commandId":"c","projectId":"p"}"""), projectDeletePayload("c", "p"))
        assertEquals(json("""{"name":"Demo","useProjectsFolder":true}"""), createNewProjectPayload("Demo"))
        assertEquals(json("""{"projectId":"p","title":"demo","createdAt":"t","remoteUrl":"https://x/y.git","destinationPath":"/d"}"""),
            projectCloneStartPayload("p", "demo", "t", "https://x/y.git", "/d"))
        assertEquals(json("""{"projectId":"p"}"""), projectClonePayload("p"))
        assertTrue(cloneApplied(json("""{"applied":true}"""))); assertFalse(cloneApplied(json("""{"applied":"true"}""")))
        assertEquals("SourceControlRepositoryError has no message on the wire", "Repository not found",
            refusalReason(json("""{"_tag":"SourceControlRepositoryError","provider":"github","operation":"lookup","detail":"Repository not found"}""")))
        assertEquals("m", refusalReason(json("""{"message":"m","detail":"d"}""")))
        assertNull(refusalReason(json("{}")))
    }

    private class Fixture(
        val capabilities: String = """"projectCloneTracking":true""",
        val permissions: String = """"orchestration:read","orchestration:operate","source-control:write","filesystem:read"""",
        requestTimeoutMillis: Long = 30_000,
        newProjectsRoot: String? = "/home/dev/projects",
        scratchRoot: String? = null,
        val shellProjects: String = """[{"id":"p","title":"P","workspaceRoot":"/w"}]""",
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = T3Client(scope, requestTimeoutMillis = requestTimeoutMillis)
        val server = MockWebServer()
        val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
        @Volatile var failure: String = """[{"_tag":"Fail","error":{"_tag":"ProjectMutationError","commandId":"c","message":"Project already exists at that path"}}]"""
        /** Reply per tag; null answers with [failure], [SILENT] never answers. */
        @Volatile var reply: (String) -> String? = { tag ->
            when (tag) {
                "projectClone.start" -> """{"projectId":"PID","cwd":"/home/dev/code/demo","remoteUrl":"u","repository":null}"""
                "projectClone.cancel", "projectClone.retry" -> """{"applied":true}"""
                "projects.createNew" -> """{"projectId":"p-new","workspaceRoot":"/home/dev/projects/demo"}"""
                "projects.ensureScratch" -> """{"projectId":"p-scratch"}"""
                "server.discoverSourceControl" -> ProjectCreationSessionTest().fixture().getValue("discoverSourceControl").toString()
                "sourceControl.lookupRepository" -> ProjectCreationSessionTest().fixture().getValue("lookupRepository").toString()
                "filesystem.browse" -> """{"parentPath":"/home/dev","entries":[]}"""
                else -> "{}"
            }
        }
        @Volatile var cloneSocket: Pair<WebSocket, String>? = null
        init {
            val config = """{"providers":[],${newProjectsRoot?.let { "\"newProjectsRoot\":\"$it\"," }.orEmpty()}${scratchRoot?.let { "\"scratchWorkspaceRoot\":\"$it\"," }.orEmpty()}"environment":{"platform":{"os":"linux"},"capabilities":{$capabilities}},"settings":{"addProjectBaseDirectory":"~/code"}}"""
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.path == "/.well-known/t3/environment" -> json("""{"environmentId":"env","orchestrationProtocolVersion":2}""")
                    request.path == "/api/auth/session" -> json("""{"authenticated":true,"permissions":[$permissions]}""")
                    request.path == "/api/auth/websocket-ticket/rpc" -> json("""{"ticket":"rpc"}""")
                    request.path.orEmpty().startsWith("/ws?") -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = EffectRpc.decode(text).single()
                            if (frame.string("_tag") != "Request") return
                            val id = frame.string("id")
                            when (val tag = frame.string("tag")) {
                                "server.getConfig" -> complete(webSocket, id, config)
                                "subscribeServerConfig" -> chunk(webSocket, id, """{"version":1,"type":"snapshot","config":$config}""")
                                "orchestration.subscribeShell" -> chunk(webSocket, id, """{"kind":"snapshot","snapshot":{"snapshotSequence":10,"projects":$shellProjects,"threads":[]}},{"kind":"synchronized"}""")
                                "subscribeProjectClones" -> {
                                    calls += tag to frame.obj("payload")
                                    cloneSocket = webSocket to id
                                    chunk(webSocket, id, """[{"projectId":"p","remoteUrl":"u","destinationPath":"/w","repository":null,"phase":"running","stage":"counting","percent":null,"detail":null,"error":null,"startedAt":"t","endedAt":null,"sequence":1}]""")
                                }
                                "projects.mutate", "projects.createNew", "projects.ensureScratch", "projectClone.start", "projectClone.cancel", "projectClone.retry",
                                "server.discoverSourceControl", "sourceControl.lookupRepository", "filesystem.browse" -> {
                                    calls += tag to frame.obj("payload")
                                    val answer = reply(tag)
                                    if (answer == SILENT) return
                                    answer?.let { complete(webSocket, id, it.replace("PID", frame.obj("payload").string("projectId"))) }
                                        ?: webSocket.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Failure","cause":$failure}}""")
                                }
                            }
                        }
                    })
                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }
        suspend fun connect() {
            client.connect(SavedEnvironment("env", "Fixture", server.url("/").toString(), "bearer-secret"))
            withTimeout(30_000) { client.state.first { it.canWriteThreads && it.addProjectConfig != null } }
        }
        fun calls(tag: String) = calls.filter { it.first == tag }.map { it.second }
        override fun close() { client.close(); scope.cancel(); server.shutdown() }
        companion object {
            const val SILENT = "silent"
            fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            fun complete(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":$value}}""") }
            fun chunk(ws: WebSocket, id: String, value: String) { ws.send("""{"_tag":"Chunk","requestId":"$id","values":[$value]}""") }
        }
    }

    @Test fun configAndGatesArePublishedOnConnectAndClearedOnDisconnect() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val state = f.client.state.value
            assertEquals("/home/dev/projects", state.addProjectConfig?.newProjectsRoot)
            assertEquals("~/code", state.addProjectConfig?.baseDirectory)
            assertTrue(state.canReadFiles); assertTrue(state.canCreateProjects); assertTrue(state.canCloneProjects)
            f.client.disconnect()
            val after = f.client.state.value
            assertNull(after.addProjectConfig); assertFalse(after.canReadFiles); assertFalse(after.canCreateProjects); assertFalse(after.canCloneProjects)
            assertTrue(after.projectClones.isEmpty())
        }
        Fixture(capabilities = "", permissions = """"orchestration:read","orchestration:operate"""").use { f ->
            f.connect()
            val state = f.client.state.value
            assertTrue(state.canCreateProjects); assertFalse(state.canCloneProjects); assertFalse(state.canReadFiles)
            assertTrue("No clone stream without projectCloneTracking", f.calls("subscribeProjectClones").isEmpty())
        }
    }

    @Test fun cloneStreamFillsAndItsEndKeepsTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            withTimeout(10_000) { f.client.state.first { it.projectClones.isNotEmpty() } }
            assertEquals(CloneStage.Counting, f.client.state.value.projectClones.getValue("p").stage)
            val (ws, id) = f.cloneSocket!!
            Fixture.chunk(ws, id, "[]")
            withTimeout(10_000) { f.client.state.first { it.projectClones.isEmpty() } }
            Fixture.chunk(ws, id, """[{"projectId":"q","remoteUrl":"u","destinationPath":"/q","repository":null,"phase":"done","stage":"checkout","percent":100,"detail":null,"error":null,"startedAt":"t","endedAt":"t","sequence":9}]""")
            withTimeout(10_000) { f.client.state.first { it.projectClones["q"]?.phase == ClonePhase.Done } }
            ws.send("""{"_tag":"Exit","requestId":"$id","exit":{"_tag":"Success","value":null}}""")
            withTimeout(10_000) { f.client.state.first { it.projectClones.isEmpty() } }
            delay(200)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            assertTrue(f.client.state.value.canWriteThreads)
        }
    }

    @Test fun addLocalProjectSendsOnceWithClientIds() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val created = f.client.addLocalProject("env", " /home/dev/code/app/ ")
            val sent = f.calls("projects.mutate").single()
            assertEquals("project.create", sent.string("type"))
            assertEquals(created.projectId, sent.string("projectId"))
            assertTrue(sent.string("commandId").isNotBlank()); assertNotEquals(sent.string("commandId"), sent.string("projectId"))
            assertEquals("/home/dev/code/app/", sent.string("workspaceRoot")); assertEquals("app", sent.string("title"))
            assertEquals(true, sent["createWorkspaceRootIfMissing"]?.jsonPrimitive?.booleanOrNull)
        }
    }

    @Test fun anAlreadyAddedFolderSkipsTheWrite() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertEquals(CreatedProject("p", "/w", existing = true), f.client.addLocalProject("env", "/w/"))
            assertEquals(CreatedProject("p", "/w", existing = true), f.client.addLocalProject("env", "/w"))
            assertTrue(f.calls("projects.mutate").isEmpty())
        }
    }

    @Test fun refusalsKeepTheSessionAndCarryTheServerReason() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.reply = { null }
            val error = runCatching { f.client.addLocalProject("env", "/home/dev/x") }.exceptionOrNull()
            assertTrue("$error", error is ProjectCreationRefused)
            assertEquals("Project already exists at that path", error?.message)
            f.failure = """[{"_tag":"Fail","error":{"_tag":"SourceControlRepositoryError","provider":"github","operation":"clone","detail":"Destination is not empty"}}]"""
            val clone = runCatching { f.client.startProjectClone("env", "https://github.com/octo/demo.git", "/home/dev/code/demo", "demo", null) }.exceptionOrNull()
            assertTrue("$clone", clone is ProjectCreationRefused)
            assertEquals("Destination is not empty", clone?.message)
            val lookup = runCatching { f.client.lookupRepository("env", "github", "octo/missing") }.exceptionOrNull()
            assertEquals("Destination is not empty", (lookup as? ProjectCreationRefused)?.message)
            assertEquals(1, f.calls("projects.mutate").size); assertEquals(1, f.calls("projectClone.start").size)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun anUnansweredCreateIsUncertainNeverResentAndReconcilesById() = runBlocking<Unit> {
        Fixture(requestTimeoutMillis = 500).use { f ->
            f.connect()
            f.reply = { Fixture.SILENT }
            val error = runCatching { f.client.addLocalProject("env", "/home/dev/slow") }.exceptionOrNull()
            assertTrue("$error", error is ProjectCreationUncertain)
            val projectId = (error as ProjectCreationUncertain).projectId
            assertEquals(f.calls("projects.mutate").single().string("projectId"), projectId)
            assertNotEquals(ConnectionStatus.Connected, f.client.state.value.connection)
            // Writes stay off until a reconnect; nothing is sent again.
            assertTrue(runCatching { f.client.addLocalProject("env", "/home/dev/other") }.isFailure)
            delay(300)
            assertEquals(1, f.calls("projects.mutate").size)
            assertFalse("The project never reached the shell", f.client.awaitProject("env", projectId!!, 200))
            assertTrue(f.client.awaitProject("env", "p", 200))
            assertFalse("Another environment never matches", f.client.awaitProject("other", "p", 100))
        }
    }

    @Test fun nothingIsSentWhileDisconnectedOrOnAnotherMachine() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertTrue(runCatching { f.client.addLocalProject("other", "/x") }.exceptionOrNull() is ProjectCreationNotSent)
            assertTrue(runCatching { f.client.createNewProject("other", "Demo") }.isFailure)
            f.client.disconnect()
            val offline = runCatching { f.client.createNewProject("env", "Demo") }.exceptionOrNull()
            assertTrue("$offline", offline is ProjectCreationNotSent)
            assertTrue(runCatching { f.client.startProjectClone("env", "u", "/d", "d", null) }.isFailure)
            assertTrue(runCatching { f.client.browseDirectories("env", "~") }.isFailure)
            assertTrue(f.calls.none { it.first != "subscribeProjectClones" })
        }
    }

    @Test fun writesForAnotherMachineAreNotSent() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            val writes: List<Pair<String, suspend () -> Any>> = listOf(
                "clone" to { f.client.startProjectClone("other", "https://github.com/octo/demo.git", "/d", "d", null) },
                "createNew" to { f.client.createNewProject("other", "Demo") },
                "cancel" to { f.client.cancelProjectClone("other", "p") },
                "retry" to { f.client.retryProjectClone("other", "p") },
                "remove" to { f.client.removeProject("other", "p") },
            )
            writes.forEach { (name, write) ->
                val error = runCatching { write() }.exceptionOrNull()
                assertTrue("$name: $error", error is ProjectCreationNotSent)
            }
            assertTrue(f.calls.none { it.first != "subscribeProjectClones" })
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun localChecksRefuseBeforeSending() = runBlocking<Unit> {
        Fixture(capabilities = "", newProjectsRoot = null).use { f ->
            f.connect()
            assertEquals("Windows-style paths are only supported on Windows environments.",
                runCatching { f.client.addLocalProject("env", "C:\\code") }.exceptionOrNull()?.message)
            assertTrue(runCatching { f.client.addLocalProject("env", "./rel") }.exceptionOrNull() is ProjectCreationRefused)
            assertTrue(runCatching { f.client.createNewProject("env", "Demo") }.exceptionOrNull() is ProjectCreationRefused)
            assertTrue(runCatching { f.client.startProjectClone("env", "u", "/d", "d", null) }.exceptionOrNull() is ProjectCreationRefused)
            assertTrue(runCatching { f.client.cancelProjectClone("env", "p") }.exceptionOrNull() is ProjectCreationRefused)
            assertTrue(f.calls.isEmpty())
        }
        Fixture().use { f ->
            f.connect()
            assertEquals("Enter a project name.", runCatching { f.client.createNewProject("env", "  ") }.exceptionOrNull()?.message)
            assertTrue(runCatching { f.client.createNewProject("env", "x".repeat(201)) }.exceptionOrNull() is ProjectCreationRefused)
            assertTrue(f.calls("projects.createNew").isEmpty())
        }
    }

    @Test fun createNewCloneAndActionsRoundTrip() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertEquals(CreatedProject("p-new", "/home/dev/projects/demo"), f.client.createNewProject("env", " Demo "))
            assertEquals(json("""{"name":"Demo","useProjectsFolder":true}"""), f.calls("projects.createNew").single())
            val repo = RepositoryInfo("github", "octo/demo", "https://github.com/octo/demo.git", "git@github.com:octo/demo.git")
            val clone = f.client.startProjectClone("env", "https://github.com/octo/demo.git", "~/code/demo", "demo", repo)
            val sent = f.calls("projectClone.start").single()
            assertEquals(clone.projectId, sent.string("projectId"))
            assertEquals("Home expands on the host through filesystem.browse", "/home/dev/code/demo", sent.string("destinationPath"))
            assertNull("Only remoteUrl names the repository (T3 mobile)", sent["repository"]); assertNull(sent["provider"])
            assertEquals("https://github.com/octo/demo.git", sent.string("remoteUrl"))
            assertTrue(runCatching { java.time.Instant.parse(sent.string("createdAt")) }.isSuccess)
            assertEquals("/home/dev/code/demo", clone.workspaceRoot)
            assertTrue(f.client.cancelProjectClone("env", clone.projectId))
            assertTrue(f.client.retryProjectClone("env", clone.projectId))
            assertEquals(json("""{"projectId":"${clone.projectId}"}"""), f.calls("projectClone.cancel").single())
            f.client.removeProject("env", clone.projectId)
            val delete = f.calls("projects.mutate").single()
            assertEquals("project.delete", delete.string("type")); assertNull(delete["force"])
        }
    }

    @Test fun projectRepositoryIdentityParsesAndToleratesAbsence() {
        val project = fixture().getValue("shellProjectWithRepositoryIdentity").jsonObject
        assertEquals("github.com/octo/demo", projectRepositoryKey(project))
        assertTrue(RepositoryKeys.sameRepository(projectRepositoryKey(project), "git@github.com:octo/demo.git"))
        assertNull(projectRepositoryKey(json("""{"id":"p","repositoryIdentity":null}""")))
        assertNull(projectRepositoryKey(json("""{"id":"p"}""")))
        assertNull(projectRepositoryKey(json("""{"repositoryIdentity":{"canonicalKey":"  "}}""")))
        assertEquals("gitlab.com/g/p", projectRepositoryKey(json("""{"repositoryIdentity":{"_tag":"Some","value":{"canonicalKey":"gitlab.com/g/p"}}}""")))
    }

    @Test fun shellProjectsCarryTheirRepositoryKey() = runBlocking<Unit> {
        val identity = fixture().getValue("shellProjectWithRepositoryIdentity").toString()
        Fixture(shellProjects = """[{"id":"p","title":"P","workspaceRoot":"/w"},$identity]""").use { f ->
            f.connect()
            val projects = withTimeout(10_000) { f.client.state.first { it.projects.size == 2 } }.projects
            assertNull(projects.single { it.id == "p" }.repositoryKey)
            assertEquals("github.com/octo/demo", projects.single { it.id == "p-demo" }.repositoryKey)
        }
    }

    @Test fun settingsBeforeAnyConfigAreKept() {
        val settings = json("""{"addProjectBaseDirectory":"~/src","ghqCloneLayout":true}""")
        val alone = addProjectSourceWithSettings(null, settings)
        assertEquals("~/src", addProjectConfig(alone).baseDirectory); assertTrue(addProjectConfig(alone).ghqCloneLayout)
        val merged = addProjectSourceWithSettings(json("""{"newProjectsRoot":"/p","settings":{"addProjectBaseDirectory":"~/old"}}"""), settings)
        assertEquals("/p", addProjectConfig(merged).newProjectsRoot); assertEquals("~/src", addProjectConfig(merged).baseDirectory)
    }

    @Test fun cloneStreamMarksItselfLoadedPerConnection() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            withTimeout(10_000) { f.client.state.first { it.projectClonesLoaded } }
            f.client.disconnect()
            assertFalse(f.client.state.value.projectClonesLoaded)
        }
        Fixture(capabilities = "").use { f ->
            f.connect()
            delay(200)
            assertFalse("Without clone tracking there is no stream to wait for (Start is not held)", f.client.state.value.projectClonesLoaded)
        }
    }

    @Test fun readsParseAndNeverFailTheSession() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertEquals(listOf("github", "gitlab", "bitbucket"), f.client.discoverSourceControl("env").map { it.kind })
            assertEquals("octo/demo", f.client.lookupRepository("env", "github", " octo/demo ").nameWithOwner)
            assertEquals(json("""{"provider":"github","repository":"octo/demo"}"""), f.calls("sourceControl.lookupRepository").single())
            f.reply = { null }
            f.failure = """[{"_tag":"Fail","error":{"_tag":"FilesystemBrowseError","failure":"read_directory_failed","parentPath":"/home/dev/new","pathMissing":true,"message":"missing"}}]"""
            assertEquals(BrowseResult("/home/dev/new", emptyList(), pathMissing = true), f.client.browseDirectories("env", "/home/dev/new/"))
            f.failure = """[{"_tag":"Fail","error":{"_tag":"EnvironmentAuthorizationError","message":"Missing scope"}}]"""
            assertTrue(f.client.discoverSourceControl("env").isEmpty())
            assertEquals("Missing scope", runCatching { f.client.browseDirectories("env", "/etc") }.exceptionOrNull()?.message)
            assertEquals(ConnectionStatus.Connected, f.client.state.value.connection)
        }
    }

    @Test fun anUnusableProjectsFolderReachesTheUser() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            f.reply = { null }
            f.failure = """[{"_tag":"Fail","error":{"_tag":"OrchestrationDispatchCommandError","message":"The projects folder /mnt/code is not available."}}]"""
            val refused = runCatching { f.client.createNewProject("env", "Demo") }.exceptionOrNull()
            assertTrue("$refused", refused is ProjectCreationRefused)
            assertEquals("The projects folder /mnt/code is not available.", refused?.message)
            assertEquals("Never replayed", 1, f.calls("projects.createNew").size)
        }
    }

    @Test fun ensureScratchProjectSendsOneEmptyRequestAndReturnsItsId() = runBlocking<Unit> {
        Fixture(scratchRoot = "/home/dev/scratch").use { f ->
            f.connect()
            assertTrue(f.client.state.value.canOpenScratchProject)
            assertEquals("p-scratch", f.client.ensureScratchProject("env"))
            assertEquals(json("{}"), f.calls("projects.ensureScratch").single())
            f.reply = { null }
            f.failure = """[{"_tag":"Fail","error":{"_tag":"OrchestrationDispatchCommandError","message":"No folder"}}]"""
            val refused = runCatching { f.client.ensureScratchProject("env") }.exceptionOrNull()
            assertTrue("$refused", refused is ProjectCreationRefused); assertEquals("No folder", refused?.message)
        }
    }

    @Test fun ensureScratchProjectNeedsAScratchRootAndTheOperateScope() = runBlocking<Unit> {
        Fixture().use { f ->
            f.connect()
            assertFalse(f.client.state.value.canOpenScratchProject)
            assertTrue(runCatching { f.client.ensureScratchProject("env") }.exceptionOrNull() is ProjectCreationRefused)
            assertTrue(f.calls("projects.ensureScratch").isEmpty())
        }
    }

    @Test fun ensureScratchProjectWithoutAReplyIsUncertainAndNotResent() = runBlocking<Unit> {
        Fixture(scratchRoot = "/home/dev/scratch", requestTimeoutMillis = 500).use { f ->
            f.connect()
            f.reply = { Fixture.SILENT }
            assertTrue(runCatching { f.client.ensureScratchProject("env") }.exceptionOrNull() is ProjectCreationUncertain)
            assertEquals(1, f.calls("projects.ensureScratch").size)
        }
    }
}
