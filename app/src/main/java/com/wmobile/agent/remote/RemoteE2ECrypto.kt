package com.wmobile.agent.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class RemoteE2EKeyMismatchException(val remoteKid: String?) :
    IllegalStateException("端到端密钥不匹配" + if (remoteKid.isNullOrBlank()) "" else "（电脑端指纹：$remoteKid）")

class RemoteE2ERequiredException(val remoteKid: String?) :
    IllegalStateException("电脑端要求端到端加密")

object RemoteE2E {
    const val VERSION = 1
    const val ALGORITHM = "A256GCM"
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128
    const val CHUNK_SIZE = 32 * 1024
    const val MAX_PLAINTEXT_BYTES = 512 * 1024
    const val MAX_PARTS = 64
    private const val KEY_PREFIX = "wmobile-e2e-v1:"
    private const val SALT = "wmobile-e2e-v1"
    private const val INFO_UP = "wmobile-e2e-v1 up"
    private const val INFO_DOWN = "wmobile-e2e-v1 down"
    private const val INFO_KID = "wmobile-e2e-v1 key-id"
    private val base64UrlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val base64UrlDecoder: Base64.Decoder = Base64.getUrlDecoder()
    private val base64UrlPattern = Regex("^[A-Za-z0-9_-]+$")
    private val hex32Pattern = Regex("^[0-9a-f]{32}$")
    private val random = SecureRandom()

    fun base64UrlEncode(bytes: ByteArray): String = base64UrlEncoder.encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray? {
        if (text.isEmpty() || !base64UrlPattern.matches(text)) return null
        return runCatching { base64UrlDecoder.decode(text) }.getOrNull()
    }

    fun encodeHex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return encodeHex(data)
    }

    fun generateClientId(): String = randomHex(16)

    fun normalizeKey(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith(KEY_PREFIX, ignoreCase = true)) {
            trimmed.substring(KEY_PREFIX.length).trim()
        } else {
            trimmed
        }
    }

    fun decodeKey(raw: String): ByteArray? {
        val bytes = base64UrlDecode(normalizeKey(raw)) ?: return null
        return bytes.takeIf { it.size == KEY_BYTES }
    }

    fun validateKey(raw: String): String? {
        if (normalizeKey(raw).isEmpty()) return "请输入或扫描端到端密钥"
        if (decodeKey(raw) == null) return "端到端密钥无效：应为 32 字节随机密钥的 Base64URL 文本（43 位）"
        return null
    }

    fun keyFingerprint(raw: String): String? = deriveKeys(raw)?.kid

    fun deriveKeys(raw: String): KeyMaterial? {
        val root = decodeKey(raw) ?: return null
        val salt = SALT.toByteArray(StandardCharsets.UTF_8)
        val prk = hkdfExtract(salt, root)
        val upKey = hkdfExpand(prk, INFO_UP.toByteArray(StandardCharsets.UTF_8), KEY_BYTES)
        val downKey = hkdfExpand(prk, INFO_DOWN.toByteArray(StandardCharsets.UTF_8), KEY_BYTES)
        val kid = encodeHex(hkdfExpand(prk, INFO_KID.toByteArray(StandardCharsets.UTF_8), 8))
        return KeyMaterial(root = root, upKey = upKey, downKey = downKey, kid = kid)
    }

    fun aad(
        alg: String,
        kid: String,
        device: String,
        dir: String,
        from: String,
        seq: Long,
        msgId: String,
        part: Int,
        parts: Int,
        nonce: String,
    ): ByteArray = buildString {
        append("wmobile-e2e-v1\n")
        append("alg=$alg\n")
        append("kid=$kid\n")
        append("device=$device\n")
        append("dir=$dir\n")
        append("from=$from\n")
        append("seq=$seq\n")
        append("msgId=$msgId\n")
        append("part=$part\n")
        append("parts=$parts\n")
        append("nonce=$nonce")
    }.toByteArray(StandardCharsets.UTF_8)

    fun isHex32(value: String): Boolean = hex32Pattern.matches(value)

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

    internal fun deriveRawKeys(rootKey: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        require(rootKey.size == KEY_BYTES)
        val salt = SALT.toByteArray(StandardCharsets.UTF_8)
        val prk = hkdfExtract(salt, rootKey)
        val up = hkdfExpand(prk, INFO_UP.toByteArray(StandardCharsets.UTF_8), KEY_BYTES)
        val down = hkdfExpand(prk, INFO_DOWN.toByteArray(StandardCharsets.UTF_8), KEY_BYTES)
        val kid = hkdfExpand(prk, INFO_KID.toByteArray(StandardCharsets.UTF_8), 8)
        return Triple(up, down, kid)
    }
}

data class KeyMaterial(
    val root: ByteArray,
    val upKey: ByteArray,
    val downKey: ByteArray,
    val kid: String,
)

sealed interface RemotePhoneDecryptResult {
    data class Payload(val payload: JsonObject) : RemotePhoneDecryptResult
    data object Incomplete : RemotePhoneDecryptResult
    data object Ignored : RemotePhoneDecryptResult
    data class KeyMismatch(val remoteKid: String?) : RemotePhoneDecryptResult
    data class E2ERequired(val remoteKid: String?) : RemotePhoneDecryptResult
}

/**
 * 手机端加解密器：
 * - 发送：明文 JSON -> 加密信封（dir=up, from=phone:<clientId>），大载荷按 32KiB 分片
 * - 接收：电脑端信封（dir=down, from=host），校验 kid/device/方向、AEAD、防重放与分片重组
 */
class RemotePhoneE2ECodec(
    private val deviceId: String,
    e2eKey: String,
    private val clientId: String,
    private val nextOutboundSeq: () -> Long,
    private val hostLastSeq: () -> Long,
    private val saveHostLastSeq: (Long) -> Unit,
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val keys = RemoteE2E.deriveKeys(e2eKey)
        ?: throw IllegalArgumentException("端到端密钥无效")
    val kid: String get() = keys.kid
    private val random = SecureRandom()
    private val pendingLock = Any()
    private val pending = LinkedHashMap<String, PendingMessage>()

    private data class PendingMessage(
        val parts: Int,
        val received: MutableMap<Int, ByteArray> = HashMap(),
        val createdAt: Long = System.currentTimeMillis(),
    )

    fun encrypt(payload: JsonObject): List<JsonObject> {
        val plaintext = payload.toString().toByteArray(StandardCharsets.UTF_8)
        require(plaintext.size <= RemoteE2E.MAX_PLAINTEXT_BYTES) { "加密载荷过大" }
        val parts = maxOf(1, (plaintext.size + RemoteE2E.CHUNK_SIZE - 1) / RemoteE2E.CHUNK_SIZE)
        require(parts <= RemoteE2E.MAX_PARTS) { "加密载荷分片过多" }
        val msgId = RemoteE2E.randomHex(16)
        val from = "phone:$clientId"
        val envelopes = ArrayList<JsonObject>(parts)
        for (part in 0 until parts) {
            val start = part * RemoteE2E.CHUNK_SIZE
            val end = minOf(plaintext.size, start + RemoteE2E.CHUNK_SIZE)
            val chunk = plaintext.copyOfRange(start, end)
            val seq = nextOutboundSeq()
            val nonce = ByteArray(RemoteE2E.NONCE_BYTES).also(random::nextBytes)
            val nonceB64 = RemoteE2E.base64UrlEncode(nonce)
            val aad = RemoteE2E.aad(
                alg = RemoteE2E.ALGORITHM,
                kid = keys.kid,
                device = deviceId,
                dir = "up",
                from = from,
                seq = seq,
                msgId = msgId,
                part = part,
                parts = parts,
                nonce = nonceB64,
            )
            val ct = RemoteE2E.encryptGcm(keys.upKey, nonce, chunk, aad)
            envelopes += buildJsonObject {
                put("e2e", RemoteE2E.VERSION)
                put("alg", RemoteE2E.ALGORITHM)
                put("kid", keys.kid)
                put("device", deviceId)
                put("dir", "up")
                put("from", from)
                put("seq", seq)
                put("msgId", msgId)
                put("part", part)
                put("parts", parts)
                put("nonce", nonceB64)
                put("ct", RemoteE2E.base64UrlEncode(ct))
            }
        }
        return envelopes
    }

    fun decrypt(envelope: JsonObject): RemotePhoneDecryptResult {
        val e2eVersion = envelope.int("e2e")
        if (e2eVersion == null) return RemotePhoneDecryptResult.E2ERequired(null)
        if (e2eVersion != RemoteE2E.VERSION) {
            return RemotePhoneDecryptResult.E2ERequired(envelope.string("kid"))
        }
        val remoteKid = envelope.string("kid")
        val error = envelope.string("error")
        if (error != null) {
            return when (error) {
                "kid_mismatch" -> RemotePhoneDecryptResult.KeyMismatch(remoteKid)
                "e2e_required" -> RemotePhoneDecryptResult.E2ERequired(remoteKid)
                else -> RemotePhoneDecryptResult.Ignored
            }
        }
        if (remoteKid == null) return RemotePhoneDecryptResult.E2ERequired(null)
        if (remoteKid != keys.kid) return RemotePhoneDecryptResult.KeyMismatch(remoteKid)
        if (envelope.string("alg") != RemoteE2E.ALGORITHM) return RemotePhoneDecryptResult.Ignored
        if (envelope.string("device") != deviceId) return RemotePhoneDecryptResult.Ignored
        if (envelope.string("dir") != "down") return RemotePhoneDecryptResult.Ignored
        if (envelope.string("from") != "host") return RemotePhoneDecryptResult.Ignored
        val seq = envelope.long("seq")?.takeIf { it > 0 } ?: return RemotePhoneDecryptResult.Ignored
        val msgId = envelope.string("msgId")?.takeIf { RemoteE2E.isHex32(it) }
            ?: return RemotePhoneDecryptResult.Ignored
        val part = envelope.int("part") ?: return RemotePhoneDecryptResult.Ignored
        val parts = envelope.int("parts") ?: return RemotePhoneDecryptResult.Ignored
        if (part < 0 || parts < 1 || parts > RemoteE2E.MAX_PARTS || part >= parts) {
            return RemotePhoneDecryptResult.Ignored
        }
        val nonceB64 = envelope.string("nonce") ?: return RemotePhoneDecryptResult.Ignored
        val nonce = RemoteE2E.base64UrlDecode(nonceB64) ?: return RemotePhoneDecryptResult.Ignored
        if (nonce.size != RemoteE2E.NONCE_BYTES) return RemotePhoneDecryptResult.Ignored
        val ciphertext = envelope.string("ct")?.let(RemoteE2E::base64UrlDecode)
            ?: return RemotePhoneDecryptResult.Ignored
        if (ciphertext.size < 16) return RemotePhoneDecryptResult.Ignored
        val aad = RemoteE2E.aad(
            alg = RemoteE2E.ALGORITHM,
            kid = keys.kid,
            device = deviceId,
            dir = "down",
            from = "host",
            seq = seq,
            msgId = msgId,
            part = part,
            parts = parts,
            nonce = nonceB64,
        )
        val plaintext = try {
            RemoteE2E.decryptGcm(keys.downKey, nonce, ciphertext, aad)
        } catch (_: Throwable) {
            return RemotePhoneDecryptResult.Ignored
        }
        if (seq <= hostLastSeq()) return RemotePhoneDecryptResult.Ignored
        saveHostLastSeq(seq)
        if (parts == 1) {
            val parsed = parsePayload(plaintext) ?: return RemotePhoneDecryptResult.Ignored
            return RemotePhoneDecryptResult.Payload(parsed)
        }
        return collectChunk(msgId, part, parts, plaintext)
    }

    private fun collectChunk(
        msgId: String,
        part: Int,
        parts: Int,
        chunk: ByteArray,
    ): RemotePhoneDecryptResult {
        synchronized(pendingLock) {
            val now = System.currentTimeMillis()
            val iterator = pending.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value.createdAt > CHUNK_TIMEOUT_MS) iterator.remove()
            }
            if (pending.size >= MAX_PENDING_MESSAGES && !pending.containsKey(msgId)) {
                return RemotePhoneDecryptResult.Ignored
            }
            val existing = pending[msgId]
            if (existing != null && existing.parts != parts) {
                pending.remove(msgId)
                return RemotePhoneDecryptResult.Ignored
            }
            val message = existing ?: PendingMessage(parts = parts).also { pending[msgId] = it }
            if (message.received.containsKey(part)) {
                pending.remove(msgId)
                return RemotePhoneDecryptResult.Ignored
            }
            message.received[part] = chunk
            val total = message.received.values.sumOf { it.size }
            if (total > RemoteE2E.MAX_PLAINTEXT_BYTES) {
                pending.remove(msgId)
                return RemotePhoneDecryptResult.Ignored
            }
            if (message.received.size < parts) return RemotePhoneDecryptResult.Incomplete
            val combined = ByteArray(total)
            var offset = 0
            for (index in 0 until parts) {
                val bytes = message.received.remove(index) ?: run {
                    pending.remove(msgId)
                    return RemotePhoneDecryptResult.Ignored
                }
                System.arraycopy(bytes, 0, combined, offset, bytes.size)
                offset += bytes.size
            }
            pending.remove(msgId)
            val parsed = parsePayload(combined) ?: return RemotePhoneDecryptResult.Ignored
            return RemotePhoneDecryptResult.Payload(parsed)
        }
    }

    private fun parsePayload(bytes: ByteArray): JsonObject? = try {
        json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)).jsonObject
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.string(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.long(name: String): Long? =
        (this[name] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.intOrNull

    private companion object {
        const val CHUNK_TIMEOUT_MS = 30_000L
        const val MAX_PENDING_MESSAGES = 32
    }
}
