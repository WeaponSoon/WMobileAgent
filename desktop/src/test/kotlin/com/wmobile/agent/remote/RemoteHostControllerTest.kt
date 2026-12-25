package com.wmobile.agent.remote

import com.wmobile.agent.data.AesGcmSecretCipher
import com.wmobile.agent.data.AppPaths
import com.wmobile.agent.data.JsonAgentRepository
import com.wmobile.agent.data.JsonRemoteConfigStore
import com.wmobile.agent.data.LocalKeyFileProvider
import com.wmobile.agent.domain.AgentRepository
import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.RemoteConfigStatus
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.UserMessageDraft
import com.wmobile.agent.domain.Workspace
import com.wmobile.agent.domain.normalizeRemoteRelayUrl
import com.wmobile.agent.domain.validateRemoteDeviceId
import com.wmobile.agent.domain.validateRemoteRelayUrl
import com.wmobile.agent.runtime.ContextUsageSnapshot
import com.wmobile.agent.runtime.SessionManager
import com.wmobile.agent.runtime.TitleGenerationEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class RemoteHostControllerTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(30)
    @get:Rule
    val temp = TemporaryFolder()

    private class FakeSessionManager(
        private val repository: AgentRepository,
        private val scope: CoroutineScope,
    ) : SessionManager {
        override val activeSessionIds: StateFlow<Set<String>> = MutableStateFlow(emptySet())
        override val titleGenerationSessionIds: StateFlow<Set<String>> = MutableStateFlow(emptySet())
        override val titleGenerationEvents: SharedFlow<TitleGenerationEvent> = MutableSharedFlow()
        private val jobs = ConcurrentHashMap<String, Job>()

        override fun sendMessage(sessionId: String, draft: UserMessageDraft): Job {
            val job = scope.launch {
                updateActive { it + sessionId }
                try {
                    repository.appendMessage(
                        Message(
                            sessionId = sessionId,
                            role = MessageRole.USER,
                            content = draft.text,
                            status = MessageStatus.COMPLETE,
                        ),
                    )
                    val assistantId = repository.appendMessage(
                        Message(
                            sessionId = sessionId,
                            role = MessageRole.ASSISTANT,
                            content = "",
                            status = MessageStatus.STREAMING,
                        ),
                    )
                    delay(30)
                    val assistant = repository.getMessages(sessionId).firstOrNull { it.id == assistantId }
                    if (assistant != null) {
                        repository.updateMessage(assistant.copy(content = "回复：${draft.text}", status = MessageStatus.COMPLETE))
                    }
                    delay(20)
                } finally {
                    updateActive { it - sessionId }
                }
            }
            jobs[sessionId] = job
            job.invokeOnCompletion { jobs.remove(sessionId, job) }
            return job
        }

        private fun updateActive(transform: (Set<String>) -> Set<String>) {
            (activeSessionIds as MutableStateFlow<Set<String>>).update(transform)
        }

        override fun compress(sessionId: String): Job = scope.launch { }
        override fun generateTitle(sessionId: String): Job = scope.launch { }
        override suspend fun getContextUsage(sessionId: String): ContextUsageSnapshot? = null
        override fun stop(sessionId: String) {
            jobs.remove(sessionId)?.cancel()
            updateActive { it - sessionId }
        }
    }

    private class TestEnv(
        val repository: JsonAgentRepository,
        val sessionManager: FakeSessionManager,
        val controller: RemoteHostController,
        val sent: MutableList<JsonObject>,
        val scope: CoroutineScope,
        val workspaceId: String,
        val modelId: String,
        val sessionId: String,
    )

    private suspend fun createEnv(): TestEnv {
        val paths = AppPaths(temp.newFolder("data-${System.nanoTime()}").toPath())
        val cipher = AesGcmSecretCipher(AesGcmSecretCipher.defaultKeyProvider(paths.dataDir))
        val repository = JsonAgentRepository(paths, cipher)
        val workspace = Workspace(id = "ws-1", name = "项目", rootPath = temp.newFolder("ws-${System.nanoTime()}").absolutePath, createdAt = 1L)
        repository.saveWorkspace(workspace)
        repository.saveProvider(
            ProviderConfig(
                id = "p-1",
                name = "Test",
                protocol = ApiProtocol.OPENAI,
                baseUrl = "https://example.com/v1",
                modelsUrl = "https://example.com/v1/models",
            ),
        )
        val model = ModelConfig(
            id = "m-1",
            providerId = "p-1",
            remoteId = "mock-model",
            displayName = "Mock Model",
        )
        repository.saveModel(model)
        val session = Session(
            id = "s-1",
            title = "测试会话",
            workspaceId = workspace.id,
            modelId = model.id,
            createdAt = 1L,
            updatedAt = 1L,
        )
        repository.saveSession(session)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val sessionManager = FakeSessionManager(repository, scope)
        val sent = Collections.synchronizedList(ArrayList<JsonObject>())
        val controller = RemoteHostController(
            repository = repository,
            sessionManager = sessionManager,
            scope = scope,
            defaultModelIdProvider = { model.id },
            deviceName = "测试桌面端",
            send = { payload ->
                synchronized(sent) { sent.add(payload) }
            },
        )
        return TestEnv(
            repository = repository,
            sessionManager = sessionManager,
            controller = controller,
            sent = sent,
            scope = scope,
            workspaceId = workspace.id,
            modelId = model.id,
            sessionId = session.id,
        )
    }

    private suspend fun TestEnv.awaitMessage(timeoutMs: Long = 3_000, predicate: (JsonObject) -> Boolean): JsonObject {
        var found: JsonObject? = null
        withTimeout(timeoutMs) {
            while (found == null) {
                found = synchronized(sent) { sent.firstOrNull(predicate) }
                if (found == null) delay(15)
            }
        }
        return found!!
    }

    private fun response(id: String) = JsonObject(
        mapOf(
            "type" to JsonPrimitive("response"),
            "id" to JsonPrimitive(id),
            "ok" to JsonPrimitive(true),
        ),
    )

    private fun JsonObject.isResponse(id: String): Boolean =
        this["type"]?.jsonPrimitive?.contentOrNull == "response" &&
            this["id"]?.jsonPrimitive?.contentOrNull == id

    private fun JsonObject.isSessionEvent(sessionId: String): Boolean =
        this["type"]?.jsonPrimitive?.contentOrNull == "event" &&
            this["event"]?.jsonPrimitive?.contentOrNull == "session.messages" &&
            this["sessionId"]?.jsonPrimitive?.contentOrNull == sessionId

    private fun JsonObject.ok(): Boolean = this["ok"]?.jsonPrimitive?.booleanOrNull == true

    @Test
    fun sessionsMetaAndMessagesQueries() = runBlocking {
        val env = createEnv()
        try {
            env.controller.handle(buildJsonObject { put("type", "meta.get"); put("id", "r-meta") })
            val meta = env.awaitMessage { it.isResponse("r-meta") }
            assertTrue(meta.ok())
            val metaData = meta["data"]!!.jsonObject
            assertEquals("ws-1", metaData["workspaces"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("m-1", metaData["models"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)
            assertEquals("m-1", metaData["defaultModelId"]!!.jsonPrimitive.content)

            env.controller.handle(buildJsonObject { put("type", "sessions.list"); put("id", "r-list") })
            val list = env.awaitMessage { it.isResponse("r-list") }
            assertTrue(list.ok())
            val sessionData = list["data"]!!.jsonObject["sessions"]!!.jsonArray[0].jsonObject
            assertEquals("测试会话", sessionData["title"]!!.jsonPrimitive.content)

            env.controller.handle(
                buildJsonObject {
                    put("type", "session.messages")
                    put("id", "r-msgs")
                    put("sessionId", "s-1")
                },
            )
            val msgs = env.awaitMessage { it.isResponse("r-msgs") }
            assertTrue(msgs.ok())
            assertEquals(0, msgs["data"]!!.jsonObject["messages"]!!.jsonArray.size)
            assertEquals(false, msgs["data"]!!.jsonObject["active"]!!.jsonPrimitive.booleanOrNull)
        } finally {
            env.controller.close()
            env.scope.cancel()
        }
    }

    @Test
    fun subscribeAndChatSendPushStreamingUpdatesAndDeduplicateRetry() = runBlocking {
        val env = createEnv()
        try {
            env.controller.handle(
                buildJsonObject {
                    put("type", "session.subscribe")
                    put("id", "r-sub")
                    put("sessionId", "s-1")
                },
            )
            env.awaitMessage { it.isResponse("r-sub") }
            env.awaitMessage { it.isSessionEvent("s-1") }

            env.controller.handle(
                buildJsonObject {
                    put("type", "chat.send")
                    put("id", "r-send")
                    put("sessionId", "s-1")
                    put("text", "你好")
                },
            )
            val accepted = env.awaitMessage { it.isResponse("r-send") }
            assertTrue(accepted.ok())

            env.awaitMessage { event ->
                event.isSessionEvent("s-1") &&
                    event["data"]?.jsonObject?.get("messages")?.jsonArray.orEmpty().any { item ->
                        val obj = item.jsonObject
                        obj["role"]?.jsonPrimitive?.contentOrNull == "USER" &&
                            obj["content"]?.jsonPrimitive?.contentOrNull == "你好"
                    }
            }
            env.awaitMessage { event ->
                event.isSessionEvent("s-1") &&
                    event["data"]?.jsonObject?.get("messages")?.jsonArray.orEmpty().any { item ->
                        val obj = item.jsonObject
                        obj["role"]?.jsonPrimitive?.contentOrNull == "ASSISTANT" &&
                            obj["content"]?.jsonPrimitive?.contentOrNull == "回复：你好" &&
                            obj["status"]?.jsonPrimitive?.contentOrNull == "COMPLETE"
                    }
            }
            env.awaitMessage { event ->
                event.isSessionEvent("s-1") &&
                    event["data"]?.jsonObject?.get("active")?.jsonPrimitive?.booleanOrNull == false
            }

            // 同一个请求 id 重试不应重复发送用户消息
            env.controller.handle(
                buildJsonObject {
                    put("type", "chat.send")
                    put("id", "r-send")
                    put("sessionId", "s-1")
                    put("text", "你好")
                },
            )
            delay(200)
            val userMessages = env.repository.getMessages("s-1").filter { it.role == MessageRole.USER }
            assertEquals(1, userMessages.size)
        } finally {
            env.controller.close()
            env.scope.cancel()
        }
    }

    @Test
    fun createSessionValidatesAndPersists() = runBlocking {
        val env = createEnv()
        try {
            env.controller.handle(
                buildJsonObject {
                    put("type", "session.create")
                    put("id", "r-create")
                    put("workspaceId", env.workspaceId)
                    put("modelId", env.modelId)
                    put("title", "手机创建的会话")
                },
            )
            val response = env.awaitMessage { it.isResponse("r-create") }
            assertTrue(response.ok())
            val session = response["data"]!!.jsonObject["session"]!!.jsonObject
            val newId = session["id"]!!.jsonPrimitive.content
            assertEquals("手机创建的会话", session["title"]!!.jsonPrimitive.content)
            val persisted = env.repository.getSession(newId)
            assertNotNull(persisted)
            assertTrue(persisted!!.titleLocked)

            env.controller.handle(
                buildJsonObject {
                    put("type", "session.create")
                    put("id", "r-create-bad")
                    put("workspaceId", "missing")
                    put("modelId", env.modelId)
                },
            )
            val bad = env.awaitMessage { it.isResponse("r-create-bad") }
            assertFalse(bad.ok())
            assertNotNull(bad["error"]?.jsonPrimitive?.contentOrNull)

            env.controller.handle(
                buildJsonObject {
                    put("type", "unknown.command")
                    put("id", "r-unknown")
                },
            )
            val unknown = env.awaitMessage { it.isResponse("r-unknown") }
            assertFalse(unknown.ok())
        } finally {
            env.controller.close()
            env.scope.cancel()
        }
    }

    @Test
    fun remoteConfigStoreEncryptsTokenAndValidatesInput() = runBlocking {
        val paths = AppPaths(temp.newFolder("cfg-${System.nanoTime()}").toPath())
        val cipher = AesGcmSecretCipher(LocalKeyFileProvider(paths.dataDir.resolve("master.key")))
        val store = JsonRemoteConfigStore(paths, cipher)
        assertTrue(store.getConfigStatus() is RemoteConfigStatus.NotConfigured)

        val testE2eKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        store.saveConfig(" https://relay.example.com/ ", " pc ", "secret-token-123", testE2eKey, true)
        val raw = java.nio.file.Files.readString(paths.remoteConfigFile)
        assertFalse(raw.contains("secret-token-123"))
        assertFalse(raw.contains(testE2eKey))
        val status = store.getConfigStatus() as RemoteConfigStatus.Ready
        assertEquals("https://relay.example.com", status.config.relayUrl)
        assertEquals("pc", status.config.deviceId)
        assertEquals("secret-token-123", status.config.token)
        assertEquals(testE2eKey, status.config.e2eKey)
        assertTrue(status.config.enabled)

        val reloaded = JsonRemoteConfigStore(paths, cipher).getConfigStatus() as RemoteConfigStatus.Ready
        assertEquals("secret-token-123", reloaded.config.token)
        assertEquals(testE2eKey, reloaded.config.e2eKey)

        assertEquals("https://relay.example.com", normalizeRemoteRelayUrl(" https://relay.example.com/ "))
        assertNull(validateRemoteRelayUrl("https://relay.example.com"))
        assertNotNull(validateRemoteRelayUrl("ftp://relay.example.com"))
        assertNull(validateRemoteDeviceId("family-pc_1"))
        assertNotNull(validateRemoteDeviceId("bad device id!"))
    }
}
