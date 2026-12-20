package com.wmobile.agent.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.wmobile.agent.domain.GitAuthTarget
import com.wmobile.agent.domain.GitCredentialSecret
import com.wmobile.agent.domain.GitCredentialSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class GitCredentialException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

class GitCredentialCipher {
    fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val result = try {
            cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        } catch (e: GeneralSecurityException) {
            throw GitCredentialException("Git 凭据加密失败", e)
        }
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(result, Base64.NO_WRAP)
        return "$PREFIX$iv:$body"
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PREFIX)) {
            throw GitCredentialException("Git 凭据解密失败：加密数据格式已损坏，请重新填写该凭据")
        }
        val payload = stored.removePrefix(PREFIX)
        val separator = payload.indexOf(':')
        if (separator <= 0 || separator >= payload.length - 1) {
            throw GitCredentialException("Git 凭据解密失败：加密数据格式已损坏，请重新填写该凭据")
        }
        val ivBytes = try {
            Base64.decode(payload.substring(0, separator), Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw GitCredentialException("Git 凭据解密失败：加密数据格式已损坏，请重新填写该凭据", e)
        }
        val cipherBytes = try {
            Base64.decode(payload.substring(separator + 1), Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw GitCredentialException("Git 凭据解密失败：加密数据格式已损坏，请重新填写该凭据", e)
        }
        if (ivBytes.isEmpty() || cipherBytes.isEmpty()) {
            throw GitCredentialException("Git 凭据解密失败：加密数据格式已损坏，请重新填写该凭据")
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateExistingKey(), GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            throw GitCredentialException(
                "Git 凭据解密失败：密文已损坏或本机密钥已失效，请在“设置→Git 凭据”中更新令牌",
                e,
            )
        }
    }

    private fun getOrCreateKey(): SecretKey {
        synchronized(KEY_LOCK) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            return generator.generateKey()
        }
    }

    private fun getOrCreateExistingKey(): SecretKey {
        synchronized(KEY_LOCK) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            if (entry != null) return entry.secretKey
            return getOrCreateKey()
        }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "wmobile_agent_git_credential_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val PREFIX = "enc:v1:"
        val KEY_LOCK = Any()
    }
}

class GitCredentialStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = GitCredentialCipher()
    private val lock = Any()
    private val _credentials = MutableStateFlow<List<GitCredentialSummary>>(emptyList())
    val credentials: StateFlow<List<GitCredentialSummary>> = _credentials.asStateFlow()

    init {
        synchronized(lock) {
            _credentials.value = loadLocked().map { it.toSummary() }.sortedWith(credentialComparator)
        }
    }

    fun findForTarget(target: GitAuthTarget, username: String? = null): GitCredentialSummary? {
        synchronized(lock) {
            val rows = loadLocked()
            val candidates = rows.filter { row ->
                row.scheme == target.scheme &&
                    row.host == target.host &&
                    row.port == target.port &&
                    (username.isNullOrBlank() || row.username.equals(username.trim(), ignoreCase = true))
            }
            val best = candidates.maxByOrNull { it.lastUsedAt ?: it.updatedAt } ?: return null
            return best.toSummary()
        }
    }

    fun decrypt(summary: GitCredentialSummary): GitCredentialSecret {
        synchronized(lock) {
            val row = loadLocked().firstOrNull { it.id == summary.id }
                ?: throw GitCredentialException("Git 凭据记录不存在，请刷新后重试")
            return GitCredentialSecret(
                username = row.username,
                secret = cipher.decrypt(row.encryptedSecret),
            )
        }
    }

    fun save(
        target: GitAuthTarget,
        username: String,
        secret: String,
        allowAiAutoUse: Boolean,
        existingId: String? = null,
    ): GitCredentialSummary {
        require(target.isHttps) { "仅 HTTPS Git 凭据会被保存" }
        val cleanUsername = validateField("用户名", username)
        val cleanSecret = validateField("密码/访问令牌", secret)
        synchronized(lock) {
            val rows = loadLocked().toMutableList()
            val now = System.currentTimeMillis()
            val existingIndex = rows.indexOfFirst { row ->
                row.id == existingId ||
                    (row.scheme == target.scheme && row.host == target.host &&
                        row.port == target.port && row.username.equals(cleanUsername, ignoreCase = true))
            }
            val encrypted = cipher.encrypt(cleanSecret)
            val updated = if (existingIndex >= 0) {
                val old = rows[existingIndex]
                old.copy(
                    scheme = target.scheme,
                    host = target.host,
                    port = target.port,
                    username = cleanUsername,
                    encryptedSecret = encrypted,
                    allowAiAutoUse = allowAiAutoUse,
                    updatedAt = now,
                )
            } else {
                StoredCredential(
                    id = UUID.randomUUID().toString(),
                    scheme = target.scheme,
                    host = target.host,
                    port = target.port,
                    username = cleanUsername,
                    encryptedSecret = encrypted,
                    allowAiAutoUse = allowAiAutoUse,
                    createdAt = now,
                    updatedAt = now,
                    lastUsedAt = null,
                )
            }
            if (existingIndex >= 0) {
                rows[existingIndex] = updated
            } else {
                rows.add(updated)
            }
            persistLocked(rows)
            return updated.toSummary()
        }
    }

    fun updateCredential(
        id: String,
        username: String,
        newSecret: String?,
        allowAiAutoUse: Boolean? = null,
    ): GitCredentialSummary {
        val cleanUsername = validateField("用户名", username)
        val cleanSecret = newSecret?.takeIf { it.isNotBlank() }?.let { validateField("密码/访问令牌", it) }
        synchronized(lock) {
            val rows = loadLocked().toMutableList()
            val index = rows.indexOfFirst { it.id == id }
            if (index < 0) throw GitCredentialException("Git 凭据记录不存在，请刷新后重试")
            val old = rows[index]
            val duplicate = rows.any { other ->
                other.id != id &&
                    other.scheme == old.scheme && other.host == old.host && other.port == old.port &&
                    other.username.equals(cleanUsername, ignoreCase = true)
            }
            if (duplicate) {
                throw IllegalArgumentException("站点 ${old.displayOrigin()} 已存在用户名为 $cleanUsername 的凭据")
            }
            val now = System.currentTimeMillis()
            val updated = old.copy(
                username = cleanUsername,
                encryptedSecret = cleanSecret?.let { cipher.encrypt(it) } ?: old.encryptedSecret,
                allowAiAutoUse = allowAiAutoUse ?: old.allowAiAutoUse,
                updatedAt = now,
            )
            rows[index] = updated
            persistLocked(rows)
            return updated.toSummary()
        }
    }

    fun setAllowAiAutoUse(id: String, allow: Boolean) {
        synchronized(lock) {
            val rows = loadLocked().toMutableList()
            val index = rows.indexOfFirst { it.id == id }
            if (index < 0) return
            val old = rows[index]
            if (old.allowAiAutoUse == allow) return
            rows[index] = old.copy(allowAiAutoUse = allow, updatedAt = System.currentTimeMillis())
            persistLocked(rows)
        }
    }

    fun markUsed(id: String) {
        synchronized(lock) {
            val rows = loadLocked().toMutableList()
            val index = rows.indexOfFirst { it.id == id }
            if (index < 0) return
            rows[index] = rows[index].copy(lastUsedAt = System.currentTimeMillis())
            persistLocked(rows)
        }
    }

    fun delete(id: String) {
        synchronized(lock) {
            val rows = loadLocked().filterNot { it.id == id }
            persistLocked(rows)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            persistLocked(emptyList())
        }
    }

    private fun validateField(label: String, raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) throw IllegalArgumentException("$label 不能为空")
        if (value.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            throw IllegalArgumentException("$label 不能包含换行或控制字符")
        }
        return value
    }

    private fun loadLocked(): List<StoredCredential> {
        val raw = prefs.getString(KEY_ENTRIES, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching {
            json.decodeFromString(serializer, raw)
        }.getOrDefault(emptyList())
    }

    private fun persistLocked(rows: List<StoredCredential>) {
        val encoded = json.encodeToString(serializer, rows)
        prefs.edit().putString(KEY_ENTRIES, encoded).apply()
        _credentials.value = rows.map { it.toSummary() }.sortedWith(credentialComparator)
    }

    private fun StoredCredential.toSummary() = GitCredentialSummary(
        id = id,
        scheme = scheme,
        host = host,
        port = port,
        username = username,
        allowAiAutoUse = allowAiAutoUse,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastUsedAt = lastUsedAt,
    )

    private fun StoredCredential.displayOrigin(): String = GitAuthTarget(scheme, host, port).displayOrigin

    @Serializable
    private data class StoredCredential(
        val id: String,
        val scheme: String,
        val host: String,
        val port: Int,
        val username: String,
        val encryptedSecret: String,
        val allowAiAutoUse: Boolean = false,
        val createdAt: Long,
        val updatedAt: Long,
        val lastUsedAt: Long? = null,
    )

    private companion object {
        const val PREFS_NAME = "git_credentials"
        const val KEY_ENTRIES = "entries_v1"
        val json = Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        }
        val serializer = ListSerializer(StoredCredential.serializer())
        val credentialComparator = compareBy<GitCredentialSummary>(
            { it.host.lowercase(Locale.ROOT) },
            { it.username.lowercase(Locale.ROOT) },
        )
    }
}
