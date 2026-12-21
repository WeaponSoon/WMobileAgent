package com.wmobile.agent.data

import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.Attachment
import com.wmobile.agent.domain.AttachmentKind
import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.MessageStatus
import com.wmobile.agent.domain.ModelConfig
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.TokenUsage
import com.wmobile.agent.domain.ToolCall
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class JsonAgentRepositoryTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private fun paths() = AppPaths(temp.newFolder().toPath())
    private fun cipher(paths: AppPaths) = AesGcmSecretCipher(LocalKeyFileProvider(paths.masterKeyFile))

    @Test
    fun persistsEverythingAndEncryptsApiKeys() = runBlocking {
        val paths = paths()
        val cipher = cipher(paths)
        val repo = JsonAgentRepository(paths, cipher)
        repo.ensureDefaults()
        assertEquals(ProviderTemplates.defaults.map { it.id }.toSet(), repo.observeProviders().first().map { it.id }.toSet())

        val workspace = Workspace("w1", "任意目录", temp.root.absolutePath, createdAt = 100L)
        repo.saveWorkspace(workspace)
        val session = Session(
            id = "s1",
            title = "测试会话",
            workspaceId = "w1",
            modelId = "m1",
            reasoningLevel = "high",
            compressionThreshold = 0.7f,
            createdAt = 10L,
            updatedAt = 20L,
        )
        repo.saveSession(session)
        val providerId = "custom"
        repo.saveProvider(
            ProviderConfig(
                id = providerId,
                name = "My Provider",
                protocol = ApiProtocol.ANTHROPIC,
                baseUrl = "https://api.example.com/v1",
                modelsUrl = "https://api.example.com/v1/models",
                apiKey = "sk-secret-12345",
                headers = mapOf("X-Test" to "v1"),
                userAgent = "CustomUA/1",
                allowCleartext = false,
            ),
        )
        repo.saveModel(
            ModelConfig(
                id = "m1",
                providerId = providerId,
                remoteId = "claude-test",
                displayName = "Claude Test",
                reasoningLevels = listOf("low", "high"),
                maxOutputTokens = 4096,
                contextWindow = 200000,
                supportsImages = true,
                supportsAudio = true,
                supportsVideo = false,
            ),
        )

        val stateText = Files.readString(paths.stateFile)
        assertFalse("plaintext API key must not be written to disk", stateText.contains("sk-secret-12345"))
        assertTrue(stateText.contains("enc:v1:"))

        val id1 = repo.appendMessage(
            Message(
                sessionId = "s1",
                role = MessageRole.USER,
                content = "hello",
                attachments = listOf(
                    Attachment("a.txt", "/tmp/a.txt", "text/plain", AttachmentKind.TEXT_CONTENT, "abc"),
                ),
                createdAt = 1000L,
            ),
        )
        assertEquals(1L, id1)
        val id2 = repo.appendMessage(
            Message(
                sessionId = "s1",
                role = MessageRole.ASSISTANT,
                content = "world",
                reasoning = "thinking",
                toolCalls = listOf(ToolCall("call_1", "execute_command", "{\"command\":\"ls\"}")),
                tokenUsage = TokenUsage(inputTokens = 12, outputTokens = 3),
                status = MessageStatus.COMPLETE,
                createdAt = 1001L,
            ),
        )
        assertEquals(2L, id2)
        repo.updateMessage(
            Message(
                id = id2,
                sessionId = "s1",
                role = MessageRole.ASSISTANT,
                content = "world updated",
                status = MessageStatus.COMPLETE,
                createdAt = 1001L,
            ),
        )
        val messages = repo.getMessages("s1")
        assertEquals(listOf(1L, 2L), messages.map { it.id })
        assertEquals("hello", messages[0].content)
        assertEquals("world updated", messages[1].content)

        // 重新从磁盘加载，验证持久化与密文解密
        val reloaded = JsonAgentRepository(paths, cipher)
        assertEquals(1, reloaded.observeWorkspaces().first().size)
        assertEquals("任意目录", reloaded.observeWorkspaces().first().first().name)
        val loadedSession = reloaded.observeSessions().first().single()
        assertEquals("测试会话", loadedSession.title)
        assertEquals("high", loadedSession.reasoningLevel)
        assertEquals(0.7f, loadedSession.compressionThreshold)
        val loadedProvider = reloaded.observeProviders().first().single { it.id == providerId }
        assertEquals("sk-secret-12345", loadedProvider.apiKey)
        assertEquals(ApiProtocol.ANTHROPIC, loadedProvider.protocol)
        assertEquals(mapOf("X-Test" to "v1"), loadedProvider.headers)
        val loadedModel = reloaded.observeModels().first().single()
        assertEquals("claude-test", loadedModel.remoteId)
        assertEquals(listOf("low", "high"), loadedModel.reasoningLevels)
        assertTrue(loadedModel.supportsImages)
        assertTrue(loadedModel.supportsAudio)
        assertEquals("world updated", reloaded.getMessages("s1")[1].content)
        assertEquals("", reloaded.providerDecryptionErrors.value[providerId].orEmpty())
        // 新消息 ID 连续递增
        assertEquals(3L, reloaded.appendMessage(Message(sessionId = "s1", role = MessageRole.USER, content = "third")))
        assertTrue(Files.exists(paths.messageFile("s1")))

        reloaded.deleteSession("s1")
        assertTrue(reloaded.observeSessions().first().isEmpty())
        assertFalse(Files.exists(paths.messageFile("s1")))
    }

    @Test
    fun reportsProviderDecryptionFailureWithoutCrashing() = runBlocking {
        val paths = paths()
        val repo = JsonAgentRepository(paths, cipher(paths))
        repo.saveProvider(
            ProviderConfig(
                id = "p1",
                name = "Broken Key Provider",
                protocol = ApiProtocol.OPENAI,
                baseUrl = "https://example.com/v1",
                modelsUrl = "https://example.com/v1/models",
                apiKey = "secret",
            ),
        )
        val wrongKey = ByteArray(32) { (it + 7).toByte() }
        val brokenCipher = AesGcmSecretCipher(object : MasterKeyProvider {
            override fun getOrCreateKey(): ByteArray = wrongKey
            override fun cacheKey(): String = "test-wrong-key"
        })
        val reloaded = JsonAgentRepository(paths, brokenCipher)
        val provider = reloaded.observeProviders().first().single { it.id == "p1" }
        assertEquals("", provider.apiKey)
        val error = reloaded.providerDecryptionErrors.value["p1"]
        assertNotNull(error)
        assertTrue(error!!.contains("Broken Key Provider"))
    }

    @Test
    fun settingsAndConfigStoresPersistAndEncrypt() = runBlocking {
        val paths = paths()
        val cipher = cipher(paths)
        val settings = SettingsStore(paths)
        settings.setDefaultModelId("m1")
        settings.setFontScale(com.wmobile.agent.domain.FontScalePreference.LARGE)
        settings.setTheme(ThemePreference.DARK)
        settings.setMaxToolSteps(123)
        settings.setCloseToTray(false)
        settings.setNotifyBackgroundTasks(false)
        settings.setCustomInstructions("使用中文")
        settings.setHeadlessViewport(1440, 900, 2.0)
        settings.setLastSelectedSessionId("s9")
        settings.setLastSelectedWorkspaceId("w9")

        val reloadedSettings = SettingsStore(paths).settings.value
        assertEquals("m1", reloadedSettings.defaultModelId)
        assertEquals(com.wmobile.agent.domain.FontScalePreference.LARGE, reloadedSettings.fontScale)
        assertEquals(ThemePreference.DARK, reloadedSettings.theme)
        assertEquals(123, reloadedSettings.maxToolSteps)
        assertFalse(reloadedSettings.closeToTray)
        assertFalse(reloadedSettings.notifyBackgroundTasks)
        assertEquals("使用中文", reloadedSettings.customInstructions)
        assertEquals(1440, reloadedSettings.headlessViewportWidth)
        assertEquals(900, reloadedSettings.headlessViewportHeight)
        assertEquals(2.0, reloadedSettings.headlessDeviceScaleFactor, 0.0001)
        assertEquals("s9", reloadedSettings.lastSelectedSessionId)
        assertEquals("w9", reloadedSettings.lastSelectedWorkspaceId)

        val searchStore = JsonWebSearchConfigStore(paths, cipher)
        searchStore.saveConfig("https://api.example.com/search", "search-key", true)
        val fetchStore = JsonWebFetchConfigStore(paths, cipher)
        fetchStore.saveConfig("https://api.example.com/fetch", "fetch-key", true)
        assertFalse(Files.readString(paths.webSearchConfigFile).contains("search-key"))
        assertFalse(Files.readString(paths.webFetchConfigFile).contains("fetch-key"))

        val reloadedSearch = JsonWebSearchConfigStore(paths, cipher).getConfigStatus()
        assertTrue(reloadedSearch is com.wmobile.agent.domain.WebSearchConfigStatus.Ready)
        val searchConfig = (reloadedSearch as com.wmobile.agent.domain.WebSearchConfigStatus.Ready).config
        assertEquals("search-key", searchConfig.apiKey)
        assertTrue(searchConfig.enabled)
        val reloadedFetch = JsonWebFetchConfigStore(paths, cipher).getConfigStatus()
        assertTrue(reloadedFetch is com.wmobile.agent.domain.WebFetchConfigStatus.Ready)
        assertEquals("fetch-key", (reloadedFetch as com.wmobile.agent.domain.WebFetchConfigStatus.Ready).config.apiKey)

        val wrongCipher = AesGcmSecretCipher(object : MasterKeyProvider {
            override fun getOrCreateKey(): ByteArray = ByteArray(32) { 1 }
            override fun cacheKey(): String = "wrong-2"
        })
        val failedOptional = JsonWebFetchConfigStore(paths, wrongCipher).getConfigStatus()
        assertTrue(failedOptional is com.wmobile.agent.domain.WebFetchConfigStatus.DecryptionFailed)
        val failedSearch = JsonWebSearchConfigStore(paths, wrongCipher).getConfigStatus()
        assertTrue(failedSearch is com.wmobile.agent.domain.WebSearchConfigStatus.DecryptionFailed)
        assertTrue((failedOptional as com.wmobile.agent.domain.WebFetchConfigStatus.DecryptionFailed).message.contains("网页获取 API Key"))
    }
}
