package com.wmobile.agent.data

import com.wmobile.agent.domain.Message
import com.wmobile.agent.domain.MessageRole
import com.wmobile.agent.domain.ProviderConfig
import com.wmobile.agent.domain.ProviderTemplates
import com.wmobile.agent.domain.Session
import com.wmobile.agent.domain.Workspace
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupManagerTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    @get:Rule
    val temp = TemporaryFolder()

    private fun newPaths() = AppPaths(temp.newFolder().toPath())

    @Test
    fun exportsAndRestoresCompleteDataWithSafetyBackup() = runBlocking {
        val paths = newPaths()
        val cipher = AesGcmSecretCipher(LocalKeyFileProvider(paths.masterKeyFile))
        val repo = JsonAgentRepository(paths, cipher)
        repo.ensureDefaults()
        repo.saveProvider(
            ProviderConfig(
                id = "p1",
                name = "Test",
                protocol = com.wmobile.agent.domain.ApiProtocol.OPENAI,
                baseUrl = "https://example.com/v1",
                modelsUrl = "https://example.com/v1/models",
                apiKey = "secret-backup-key",
            ),
        )
        repo.saveWorkspace(Workspace("w1", "WS", temp.root.absolutePath, createdAt = 1))
        repo.saveSession(Session("s1", "会话", "w1", "m1", createdAt = 1, updatedAt = 2))
        repo.appendMessage(Message(sessionId = "s1", role = MessageRole.USER, content = "hello backup"))
        val settings = SettingsStore(paths)
        settings.setDefaultModelId("m1")
        settings.setTheme(ThemePreference.DARK)
        settings.setCustomInstructions("instructions-keep")
        val fetchStore = JsonWebFetchConfigStore(paths, cipher)
        fetchStore.saveConfig("https://example.com/fetch", "fetch-secret", true)
        val searchStore = JsonWebSearchConfigStore(paths, cipher)
        searchStore.saveConfig("https://example.com/search", "search-secret", true)
        val attachment = File(paths.attachmentDir("s1").toFile(), "file.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        // 不应进入备份的内容
        File(paths.cacheDir.toFile(), "cache-junk.bin").writeText("cache")
        File(paths.browserDebugProfileDir.toFile(), "profile.txt").parentFile.mkdirs()
        File(paths.browserDebugProfileDir.toFile(), "profile.txt").writeText("profile")

        val manager = BackupManager(paths)
        val backup = manager.exportBackup()
        assertTrue(Files.isRegularFile(backup))
        val entries = ZipFile(backup.toFile()).use { zip ->
            zip.entries().asSequence().map { it.name }.toList()
        }
        assertTrue(entries.contains("state.json"))
        assertTrue(entries.contains("settings.json"))
        assertTrue(entries.contains("web_fetch_config.json"))
        assertTrue(entries.contains("web_search_config.json"))
        assertTrue(entries.any { it.startsWith("messages/s1") })
        assertTrue(entries.any { it.startsWith("attachments/s1/file.bin") })
        assertFalse(entries.any { it.startsWith("cache/") })
        assertFalse(entries.any { it.startsWith("browser-debug-profile/") })
        assertFalse(entries.any { it.contains("master.key") })
        assertFalse(entries.any { it.startsWith("backups/") })

        // 修改当前数据
        repo.deleteSession("s1")
        settings.setCustomInstructions("changed")
        repo.saveWorkspace(Workspace("w2", "Other", temp.root.absolutePath, createdAt = 2))
        attachment.delete()
        assertTrue(repo.observeSessions().first().isEmpty())

        // 导入备份
        val safety = manager.importBackup(backup)
        assertTrue(Files.isRegularFile(safety))
        assertTrue(safety.fileName.toString().startsWith("pre-import-"))
        assertTrue(attachment.exists())

        val reloadedRepo = JsonAgentRepository(paths, cipher)
        assertEquals(setOf("w1"), reloadedRepo.observeWorkspaces().first().map { it.id }.toSet())
        assertEquals("会话", reloadedRepo.observeSessions().first().single().title)
        assertEquals(listOf("hello backup"), reloadedRepo.getMessages("s1").map { it.content })
        assertEquals("secret-backup-key", reloadedRepo.observeProviders().first().single { it.id == "p1" }.apiKey)
        assertEquals("instructions-keep", SettingsStore(paths).settings.value.customInstructions)
        assertEquals("fetch-secret", (JsonWebFetchConfigStore(paths, cipher).getConfigStatus() as com.wmobile.agent.domain.WebFetchConfigStatus.Ready).config.apiKey)
        assertEquals("search-secret", (JsonWebSearchConfigStore(paths, cipher).getConfigStatus() as com.wmobile.agent.domain.WebSearchConfigStatus.Ready).config.apiKey)
        // 备份列表包含刚生成的安全备份
        assertTrue(manager.listBackups().any { it.file == safety })
        // 缓存与 browser profile 不属于受管恢复范围，保持不动
        assertTrue(File(paths.cacheDir.toFile(), "cache-junk.bin").exists())
    }

    @Test
    fun ignoresZipSlipEntriesDuringImport() = runBlocking {
        val paths = newPaths()
        val cipher = AesGcmSecretCipher(LocalKeyFileProvider(paths.masterKeyFile))
        val repo = JsonAgentRepository(paths, cipher)
        repo.saveWorkspace(Workspace("w1", "WS", temp.root.absolutePath, createdAt = 1))
        val manager = BackupManager(paths)
        val backup = manager.exportBackup()

        val malicious = File(temp.root, "malicious.zip")
        ZipFile(backup.toFile()).use { source ->
            ZipOutputStream(malicious.outputStream()).use { out ->
                source.entries().asSequence().forEach { entry ->
                    if (!entry.isDirectory) {
                        out.putNextEntry(ZipEntry(entry.name))
                        source.getInputStream(entry).use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
                out.putNextEntry(ZipEntry("../evil.txt"))
                out.write("EVIL".toByteArray())
                out.closeEntry()
                out.putNextEntry(ZipEntry("/absolute-evil.txt"))
                out.write("EVIL".toByteArray())
                out.closeEntry()
            }
        }
        manager.importBackup(malicious.toPath())
        assertFalse(File(paths.dataDir.parent.toFile(), "evil.txt").exists())
        assertFalse(File("/absolute-evil.txt").exists())
        assertEquals("WS", repo.observeWorkspaces().first().single().name)
    }
}
