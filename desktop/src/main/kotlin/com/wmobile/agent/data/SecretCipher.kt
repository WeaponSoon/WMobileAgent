package com.wmobile.agent.data

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ApiKeyDecryptionException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

interface SecretCipher {
    fun encrypt(plainText: String): String
    fun decrypt(stored: String): String
}

/**
 * AES-256-GCM 加密存储 API Key。
 * 密钥优先保存在 macOS 钥匙串（通过 /usr/bin/security 访问），不可用时退回到数据目录下权限 600 的密钥文件。
 */
class AesGcmSecretCipher(
    private val keyProvider: MasterKeyProvider,
) : SecretCipher {
    private val random = SecureRandom()

    override fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        val key = keyProvider.getOrCreateKey()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
            val encoder = Base64.getEncoder().withoutPadding()
            "$PREFIX${encoder.encodeToString(iv)}:${encoder.encodeToString(encrypted)}"
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("API 密钥加密失败", e)
        }
    }

    override fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PREFIX)) return stored
        val payload = stored.removePrefix(PREFIX)
        val separator = payload.indexOf(':')
        if (separator <= 0 || separator >= payload.length - 1) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该 API Key")
        }
        val iv: ByteArray
        val cipherBytes: ByteArray
        try {
            val decoder = Base64.getDecoder()
            iv = decoder.decode(payload.substring(0, separator))
            cipherBytes = decoder.decode(payload.substring(separator + 1))
        } catch (e: IllegalArgumentException) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该 API Key", e)
        }
        if (iv.size != IV_BYTES || cipherBytes.isEmpty()) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该 API Key")
        }
        val key = keyProvider.getOrCreateKey()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiKeyDecryptionException(
                "API 密钥解密失败：密文已损坏或本机密钥已失效，请重新填写该 API Key",
                e,
            )
        }
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private const val PREFIX = "enc:v1:"
        private const val KEY_BYTES = 32
        private val KEY_LOCK = Any()
        private val sharedCache = HashMap<String, ByteArray>()

        fun default(dataDir: Path): AesGcmSecretCipher = AesGcmSecretCipher(
            defaultKeyProvider(dataDir),
        )

        fun defaultKeyProvider(dataDir: Path): MasterKeyProvider {
            val fallback = LocalKeyFileProvider(dataDir.resolve("master.key"))
            val keychain = MacKeychainProvider()
            return CachingKeyProvider(listOf(keychain, fallback))
        }

        internal fun generateKey(): ByteArray = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }

        internal class CachingKeyProvider(
            private val delegates: List<MasterKeyProvider>,
        ) : MasterKeyProvider {
            override fun cacheKey(): String = delegates.joinToString("|") { it.cacheKey() }

            override fun getOrCreateKey(): ByteArray = synchronized(KEY_LOCK) {
                sharedCache[delegates.joinToString("|") { it.cacheKey() }]?.let { return it }
                var lastError: Throwable? = null
                for (delegate in delegates) {
                    try {
                        val key = delegate.getOrCreateKey()
                        if (key.size == KEY_BYTES) {
                            sharedCache[delegate.cacheKey()] = key
                            return key
                        }
                    } catch (t: Throwable) {
                        lastError = t
                    }
                }
                throw IllegalStateException("无法初始化 API 密钥加密密钥：${lastError?.message ?: "未知错误"}", lastError)
            }
        }
    }
}

interface MasterKeyProvider {
    fun getOrCreateKey(): ByteArray
    fun cacheKey(): String
}

internal class LocalKeyFileProvider(private val keyFile: Path) : MasterKeyProvider {
    override fun cacheKey(): String = "file:${keyFile.toAbsolutePath()}"

    override fun getOrCreateKey(): ByteArray {
        synchronized(this) {
            if (Files.isRegularFile(keyFile)) {
                val raw = Files.readString(keyFile).trim()
                val decoded = runCatching { Base64.getDecoder().decode(raw) }.getOrNull()
                if (decoded != null && decoded.size == 32) return decoded
            }
            val generated = AesGcmSecretCipher.generateKey()
            Files.createDirectories(keyFile.parent)
            Files.writeString(keyFile, Base64.getEncoder().encodeToString(generated))
            runCatching {
                Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"))
            }
            return generated
        }
    }
}

/**
 * 使用 macOS 自带的 security 命令行读写通用密码条目。非 macOS 或钥匙串不可用时抛出异常，由上游回退。
 */
internal class MacKeychainProvider(
    private val service: String = "com.wmobile.agent.desktop",
    private val account: String = "api-key-master-v1",
) : MasterKeyProvider {
    override fun cacheKey(): String = "keychain:$service:$account"

    override fun getOrCreateKey(): ByteArray {
        if (!AppPaths.isMac()) throw IllegalStateException("非 macOS 环境")
        val existing = runSecurity(listOf("find-generic-password", "-s", service, "-a", account, "-w"))
        if (existing.exitCode == 0) {
            val decoded = runCatching { Base64.getDecoder().decode(existing.stdout.trim()) }.getOrNull()
            if (decoded != null && decoded.size == 32) return decoded
            // 损坏的钥匙串条目：覆盖写入新密钥
        }
        val generated = AesGcmSecretCipher.generateKey()
        val encoded = Base64.getEncoder().encodeToString(generated)
        val stored = runSecurity(
            listOf("add-generic-password", "-U", "-s", service, "-a", account, "-w", encoded),
        )
        if (stored.exitCode != 0) {
            throw IllegalStateException("写入 macOS 钥匙串失败：${stored.stderr.trim().take(200)}")
        }
        return generated
    }

    private data class CmdResult(val exitCode: Int, val stdout: String, val stderr: String)

    private fun runSecurity(args: List<String>): CmdResult {
        val process = ProcessBuilder(listOf("/usr/bin/security") + args)
            .redirectErrorStream(false)
            .start()
        val stdout = process.inputStream.bufferedReader().use { it.readText() }
        val stderr = process.errorStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return CmdResult(-1, stdout, "security 命令超时")
        }
        return CmdResult(process.exitValue(), stdout, stderr)
    }
}
