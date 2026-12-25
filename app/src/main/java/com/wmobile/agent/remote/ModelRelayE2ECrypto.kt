package com.wmobile.agent.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ModelRelayCryptoException(
    val code: String,
    message: String,
    val remoteKid: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

class ModelRelayKeys(
    val root: ByteArray,
    val c2h: ByteArray,
    val h2c: ByteArray,
    val kid: String,
)

sealed interface ModelRelayPlaintext {
    data class Control(val control: JsonObject) : ModelRelayPlaintext
    data class Body(val type: Int, val payload: ByteArray) : ModelRelayPlaintext
}

/**
 * 端到端加密模型中转协议（wmobile-model-e2e-v1）的纯 JVM 密码学实现。
 * 与 tools/model-relay/model_host.js 保持字节级兼容。
 */
object ModelRelayE2E {
    const val PROTOCOL = "wmobile-model-e2e-v1"
    const val KEY_PREFIX = "$PROTOCOL:"
    const val ALGORITHM = "A256GCM"
    const val VERSION = 1
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    const val TAG_BITS = 128
    const val CHUNK_BYTES = 24 * 1024
    const val MAX_REQUEST_BYTES = 8 * 1024 * 1024
    const val DIR_C2H = "c2h"
    const val DIR_H2C = "h2c"
    const val FT_CONTROL = 1
    const val FT_REQ_BODY = 2
    const val FT_RESP_BODY = 3

    val RID_PATTERN = Regex("^[A-Za-z0-9_-]{8,64}$")
    val DEVICE_PATTERN = Regex("^[A-Za-z0-9._-]{1,64}$")

    private const val SALT_TEXT = PROTOCOL
    private const val INFO_C2H = "$PROTOCOL c2h"
    private const val INFO_H2C = "$PROTOCOL h2c"
    private const val INFO_KID = "$PROTOCOL key-id"
    private val BASE64URL_PATTERN = Regex("^[A-Za-z0-9_-]+$")
    private val base64UrlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val base64UrlDecoder: Base64.Decoder = Base64.getUrlDecoder()
    private val random = SecureRandom()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun base64UrlEncode(bytes: ByteArray): String = base64UrlEncoder.encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray? {
        if (text.isEmpty() || !BASE64URL_PATTERN.matches(text)) return null
        val decoded = runCatching { base64UrlDecoder.decode(text) }.getOrNull() ?: return null
        // Reject non-canonical trailing bits, matching the Node host implementation.
        if (base64UrlEncode(decoded) != text) return null
        return decoded
    }

    fun encodeHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

    fun randomHex(bytes: Int): String = encodeHex(randomBytes(bytes))

    fun randomRid(): String = randomHex(16)

    fun normalizeKey(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith(KEY_PREFIX, ignoreCase = true)) {
            trimmed.substring(KEY_PREFIX.length).trim()
        } else {
            trimmed
        }
    }

    fun decodeKey(raw: String): ByteArray? {
        val normalized = normalizeKey(raw)
        if (normalized.isEmpty()) return null
        val bytes = base64UrlDecode(normalized) ?: return null
        return bytes.takeIf { it.size == KEY_BYTES }
    }

    fun validateKey(raw: String): String? {
        if (normalizeKey(raw).isEmpty()) return "请输入端到端密钥"
        if (decodeKey(raw) == null) {
            return "端到端密钥无效：应为 32 字节随机密钥的 Base64URL 文本（43 位）"
        }
        return null
    }

    fun keyFingerprint(raw: String): String? = deriveKeys(raw)?.kid

    fun deriveKeys(raw: String): ModelRelayKeys? {
        val root = decodeKey(raw) ?: return null
        val salt = SALT_TEXT.toByteArray(StandardCharsets.UTF_8)
        val prk = hkdfExtract(salt, root)
        val c2h = hkdfExpand(prk, INFO_C2H.toByteArray(StandardCharsets.UTF_8), KEY_BYTES)
        val h2c = hkdfExpand(prk, INFO_H2C.toByteArray(StandardCharsets.UTF_8), KEY_BYTES)
        val kid = encodeHex(hkdfExpand(prk, INFO_KID.toByteArray(StandardCharsets.UTF_8), 8))
        return ModelRelayKeys(root = root, c2h = c2h, h2c = h2c, kid = kid)
    }

    fun buildAad(
        kid: String,
        device: String,
        dir: String,
        rid: String,
        seq: Long,
        nonceB64: String,
    ): ByteArray = buildString {
        append(PROTOCOL)
        append('\n')
        append("alg=$ALGORITHM")
        append('\n')
        append("kid=$kid")
        append('\n')
        append("device=$device")
        append('\n')
        append("dir=$dir")
        append('\n')
        append("rid=$rid")
        append('\n')
        append("seq=$seq")
        append('\n')
        append("nonce=$nonceB64")
    }.toByteArray(StandardCharsets.UTF_8)

    fun encryptFrame(
        keys: ModelRelayKeys,
        dir: String,
        device: String,
        rid: String,
        seq: Long,
        plaintext: ByteArray,
        nonceOverride: ByteArray? = null,
    ): JsonObject {
        require(dir == DIR_C2H || dir == DIR_H2C) { "invalid direction" }
        val nonce = nonceOverride?.copyOf() ?: randomBytes(NONCE_BYTES)
        require(nonce.size == NONCE_BYTES) { "invalid nonce length" }
        val nonceB64 = base64UrlEncode(nonce)
        val key = if (dir == DIR_C2H) keys.c2h else keys.h2c
        val aad = buildAad(keys.kid, device, dir, rid, seq, nonceB64)
        val ciphertext = encryptGcm(key, nonce, plaintext, aad)
        return buildJsonObject {
            put("v", VERSION)
            put("kid", keys.kid)
            put("rid", rid)
            put("seq", seq)
            put("nonce", nonceB64)
            put("data", base64UrlEncode(ciphertext))
        }
    }

    fun decryptFrame(
        keys: ModelRelayKeys,
        dir: String,
        device: String,
        expectedRid: String,
        expectedSeq: Long,
        frame: JsonObject,
    ): ByteArray {
        require(dir == DIR_C2H || dir == DIR_H2C) { "invalid direction" }
        if (frame.numberField("v")?.toInt() != VERSION) {
            throw ModelRelayCryptoException("unsupported_version", "不支持的外层帧版本")
        }
        val kid = frame.stringField("kid")
        if (kid == null || kid != keys.kid) {
            throw ModelRelayCryptoException(
                "key_mismatch",
                "端到端密钥不匹配（电脑端指纹：${kid ?: "未知"}）",
                remoteKid = kid,
            )
        }
        if (frame.stringField("rid") != expectedRid) {
            throw ModelRelayCryptoException("bad_rid", "响应帧请求编号不匹配")
        }
        if (frame.numberField("seq") != expectedSeq) {
            throw ModelRelayCryptoException("bad_seq", "响应帧序号不匹配")
        }
        val nonceB64 = frame.stringField("nonce")
            ?: throw ModelRelayCryptoException("invalid_nonce", "响应帧 nonce 无效")
        val nonce = base64UrlDecode(nonceB64)
            ?: throw ModelRelayCryptoException("invalid_nonce", "响应帧 nonce 无效")
        if (nonce.size != NONCE_BYTES) {
            throw ModelRelayCryptoException("invalid_nonce", "响应帧 nonce 长度无效")
        }
        val data = frame.stringField("data")?.let(::base64UrlDecode)
            ?: throw ModelRelayCryptoException("invalid_frame", "响应密文数据格式无效")
        if (data.size < TAG_BYTES) {
            throw ModelRelayCryptoException("invalid_frame", "响应密文数据过短")
        }
        val aad = buildAad(keys.kid, device, dir, expectedRid, expectedSeq, nonceB64)
        val key = if (dir == DIR_C2H) keys.c2h else keys.h2c
        return try {
            decryptGcm(key, nonce, data, aad)
        } catch (t: Throwable) {
            throw ModelRelayCryptoException("decrypt_failed", "响应密文校验失败", cause = t)
        }
    }

    fun encryptGcm(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(nonce.size == NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    fun decryptGcm(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray {
        require(nonce.size == NONCE_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    fun encodeJson(obj: JsonObject): String = json.encodeToString(JsonObject.serializer(), obj)

    fun parseJsonObject(text: String): JsonObject? = try {
        json.parseToJsonElement(text) as? JsonObject
    } catch (_: Throwable) {
        null
    }

    fun makeControlFrame(control: JsonObject): ByteArray {
        val payload = encodeJson(control).toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(payload.size + 1)
        out[0] = FT_CONTROL.toByte()
        System.arraycopy(payload, 0, out, 1, payload.size)
        return out
    }

    fun makeBodyFrame(type: Int, data: ByteArray): ByteArray {
        val out = ByteArray(data.size + 1)
        out[0] = type.toByte()
        System.arraycopy(data, 0, out, 1, data.size)
        return out
    }

    fun parsePlaintext(buf: ByteArray): ModelRelayPlaintext {
        if (buf.isEmpty()) {
            throw ModelRelayCryptoException("invalid_frame", "明文帧为空")
        }
        val type = buf[0].toInt() and 0xFF
        val payloadLength = buf.size - 1
        val payload = if (payloadLength == 0) ByteArray(0) else buf.copyOfRange(1, buf.size)
        if (type == FT_CONTROL) {
            val text = String(payload, StandardCharsets.UTF_8)
            val obj = try {
                json.parseToJsonElement(text) as? JsonObject
            } catch (_: Throwable) {
                null
            } ?: throw ModelRelayCryptoException("invalid_control", "控制帧 JSON 无效")
            return ModelRelayPlaintext.Control(obj)
        }
        return ModelRelayPlaintext.Body(type, payload)
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val output = ByteArray(length)
        var offset = 0
        var counter = 1
        var previous = ByteArray(0)
        while (offset < length) {
            mac.reset()
            mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            val copy = minOf(previous.size, length - offset)
            System.arraycopy(previous, 0, output, offset, copy)
            offset += copy
            counter++
        }
        return output
    }
}

internal fun JsonObject.stringField(name: String): String? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive is JsonNull || !primitive.isString) return null
    return primitive.content
}

internal fun JsonObject.numberField(name: String): Long? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive is JsonNull || primitive.isString) return null
    return primitive.longOrNull ?: primitive.intOrNull?.toLong()
}
