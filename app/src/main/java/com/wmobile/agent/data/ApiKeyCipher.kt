package com.wmobile.agent.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ApiKeyDecryptionException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

class ApiKeyCipher {

    fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val result = try {
            cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        } catch (e: GeneralSecurityException) {
            throw IllegalStateException("API 密钥加密失败", e)
        }
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val body = Base64.encodeToString(result, Base64.NO_WRAP)
        return "$PREFIX$iv:$body"
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PREFIX)) return stored
        val payload = stored.removePrefix(PREFIX)
        val separator = payload.indexOf(':')
        if (separator <= 0 || separator >= payload.length - 1) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该供应商的 API Key")
        }
        val ivBytes = try {
            Base64.decode(payload.substring(0, separator), Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该供应商的 API Key", e)
        }
        val cipherBytes = try {
            Base64.decode(payload.substring(separator + 1), Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该供应商的 API Key", e)
        }
        if (ivBytes.isEmpty() || cipherBytes.isEmpty()) {
            throw ApiKeyDecryptionException("API 密钥解密失败：加密数据格式已损坏，请重新填写该供应商的 API Key")
        }
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateExistingKey(), GCMParameterSpec(GCM_TAG_BITS, ivBytes))
            String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiKeyDecryptionException(
                "API 密钥解密失败：密文已损坏或本机密钥已失效，请重新填写该供应商的 API Key",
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

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "wmobile_agent_api_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val PREFIX = "enc:v1:"
        private val KEY_LOCK = Any()
    }
}
