package com.wmobile.agent.remote

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class RemoteE2ECryptoTest {
    private val testKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val clientId = "0123456789abcdef0123456789abcdef"

    @Test
    fun derivesSharedKeysAndKnownVector() {
        val rootKey = ByteArray(32) { it.toByte() }
        val (up, down, kid) = RemoteE2E.deriveRawKeys(rootKey)
        assertEquals("RGV7wyusS8M_lfajPZbQIrYiMbCF-ohbE3vMYXTSxs8", RemoteE2E.base64UrlEncode(up))
        assertEquals("-f8kX67BAEqIa68a6yZE93i2vSjbTl1tfecXwIW4fgY", RemoteE2E.base64UrlEncode(down))
        assertEquals("63aa9fb056b58753", RemoteE2E.encodeHex(kid))
        assertEquals("63aa9fb056b58753", RemoteE2E.keyFingerprint(testKey))
        assertNull(RemoteE2E.validateKey(testKey))
        assertNull(RemoteE2E.validateKey("wmobile-e2e-v1:$testKey"))
        assertNotNull(RemoteE2E.validateKey("bad"))

        val nonce = ByteArray(12) { it.toByte() }
        val nonceB64 = RemoteE2E.base64UrlEncode(nonce)
        val aad = RemoteE2E.aad(
            alg = "A256GCM",
            kid = "63aa9fb056b58753",
            device = "pc",
            dir = "up",
            from = "phone:0123456789abcdef0123456789abcdef",
            seq = 42,
            msgId = "0123456789abcdef0123456789abcdef",
            part = 0,
            parts = 1,
            nonce = nonceB64,
        )
        val plaintext = """{"type":"ping","id":"vector-1"}""".toByteArray(StandardCharsets.UTF_8)
        val ct = RemoteE2E.encryptGcm(up, nonce, plaintext, aad)
        assertEquals(
            "ybQQ7rArGXEYTJEunFLK1syh_XbPWoTAX6RR2Jztx0QE2HuPQtgteujyAaBfhCw",
            RemoteE2E.base64UrlEncode(ct),
        )
        assertTrue(RemoteE2E.decryptGcm(up, nonce, ct, aad).contentEquals(plaintext))
    }

    @Test
    fun phoneCodecRoundTripsDecryptsAndRejectsBadEnvelopes() {
        val kid = "63aa9fb056b58753"
        val upKey = RemoteE2E.deriveRawKeys(ByteArray(32) { it.toByte() }).first
        val downKey = RemoteE2E.deriveRawKeys(ByteArray(32) { it.toByte() }).second
        var phoneSeq = 0L
        var hostSeq = 0L
        val codec = RemotePhoneE2ECodec(
            deviceId = "pc",
            e2eKey = testKey,
            clientId = clientId,
            nextOutboundSeq = { ++phoneSeq },
            hostLastSeq = { hostSeq },
            saveHostLastSeq = { hostSeq = it },
        )
        assertEquals(kid, codec.kid)

        val envelopes = codec.encrypt(buildJsonObject { put("type", "chat.send"); put("text", "你好") })
        assertEquals(1, envelopes.size)
        val env = envelopes.single()
        assertEquals("up", env["dir"]?.jsonPrimitive?.content)
        assertEquals("phone:$clientId", env["from"]?.jsonPrimitive?.content)
        assertEquals(1L, env["seq"]?.jsonPrimitive?.content?.toLong())
        assertFalse(env.toString().contains("你好"))

        // 用下行密钥制造一个 host->phone 信封（固定 nonce）
        fun hostEnvelope(
            seq: Long,
            payload: String,
            part: Int = 0,
            parts: Int = 1,
            msgId: String = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            key: ByteArray = downKey,
            dir: String = "down",
            device: String = "pc",
        ): JsonObject {
            val nonce = ByteArray(12) { (it + seq).toByte() }
            val nonceB64 = RemoteE2E.base64UrlEncode(nonce)
            val aad = RemoteE2E.aad("A256GCM", kid, device, dir, "host", seq, msgId, part, parts, nonceB64)
            val ct = RemoteE2E.encryptGcm(key, nonce, payload.toByteArray(StandardCharsets.UTF_8), aad)
            return buildJsonObject {
                put("e2e", 1)
                put("alg", "A256GCM")
                put("kid", kid)
                put("device", device)
                put("dir", dir)
                put("from", "host")
                put("seq", seq)
                put("msgId", msgId)
                put("part", part)
                put("parts", parts)
                put("nonce", nonceB64)
                put("ct", RemoteE2E.base64UrlEncode(ct))
            }
        }

        val first = codec.decrypt(hostEnvelope(1, """{"type":"response","id":"r1","ok":true}"""))
        assertTrue(first is RemotePhoneDecryptResult.Payload)
        assertEquals("r1", (first as RemotePhoneDecryptResult.Payload).payload["id"]?.jsonPrimitive?.content)
        assertEquals(1L, hostSeq)
        // 重放
        assertEquals(RemotePhoneDecryptResult.Ignored, codec.decrypt(hostEnvelope(1, """{"type":"response","id":"r1","ok":true}""")))
        // 篡改密文
        val tampered = hostEnvelope(2, """{"type":"ping"}""").toMutableMap()
        tampered["ct"] = kotlinx.serialization.json.JsonPrimitive("AAAA")
        assertEquals(RemotePhoneDecryptResult.Ignored, codec.decrypt(JsonObject(tampered)))
        // 错误密钥
        val wrongKey = RemoteE2E.deriveRawKeys(ByteArray(32) { (it + 1).toByte() }).second
        assertEquals(RemotePhoneDecryptResult.Ignored, codec.decrypt(hostEnvelope(3, """{"type":"ping"}""", key = wrongKey)))
        // 明文旧协议
        assertTrue(codec.decrypt(buildJsonObject { put("type", "ping") }) is RemotePhoneDecryptResult.E2ERequired)
        // 电脑端返回的密钥不匹配控制帧
        val mismatch = codec.decrypt(buildJsonObject {
            put("e2e", 1)
            put("error", "kid_mismatch")
            put("kid", "deadbeefdeadbeef")
        })
        assertTrue(mismatch is RemotePhoneDecryptResult.KeyMismatch)
        assertEquals("deadbeefdeadbeef", (mismatch as RemotePhoneDecryptResult.KeyMismatch).remoteKid)

        // 分片
        val p0 = hostEnvelope(2, "{\"type\":\"event\",\"data\":\"part0-", part = 0, parts = 2, msgId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        val p1 = hostEnvelope(3, "part1\"}", part = 1, parts = 2, msgId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        assertTrue(codec.decrypt(p0) is RemotePhoneDecryptResult.Incomplete)
        val combined = codec.decrypt(p1)
        assertTrue(combined is RemotePhoneDecryptResult.Payload)
        assertTrue((combined as RemotePhoneDecryptResult.Payload).payload["data"]!!.jsonPrimitive.content.contains("part0-part1"))

        // 大载荷上行自动分片
        val big = codec.encrypt(buildJsonObject { put("type", "ping"); put("text", "测".repeat(20000)) })
        assertTrue(big.size > 1)
        assertEquals(1, big.map { it["msgId"]!!.jsonPrimitive.content }.toSet().size)
        assertTrue(big.all { it.toString().toByteArray().size < 64 * 1024 })
    }

    @Test
    fun pairingQrPayloadParserSupportsFullUriAndRawKey() {
        val uri = "wmobile-pair://connect?url=https%3A%2F%2Frelay.example.com&device=pc&token=tok%2B123&key=$testKey"
        val parsed = RemotePairing.parse(uri)
        assertNotNull(parsed)
        assertEquals("https://relay.example.com", parsed!!.relayUrl)
        assertEquals("pc", parsed.deviceId)
        assertEquals("tok+123", parsed.token)
        assertEquals(testKey, parsed.e2eKey)

        val raw = RemotePairing.parse(testKey)
        assertNotNull(raw)
        assertEquals(testKey, raw!!.e2eKey)
        assertNull(raw.relayUrl)
        assertNull(RemotePairing.parse("invalid"))
    }
}
