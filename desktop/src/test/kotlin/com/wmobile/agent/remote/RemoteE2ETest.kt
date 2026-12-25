package com.wmobile.agent.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class RemoteE2ETest {
    @get:Rule
    val temp = TemporaryFolder()

    private val testKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    @Test
    fun keyDerivationAndKnownVectorMatchSharedSpec() {
        val rootKey = ByteArray(32) { it.toByte() }
        val (up, down, kidBytes) = RemoteE2E.deriveRawKeys(rootKey)
        assertEquals("RGV7wyusS8M_lfajPZbQIrYiMbCF-ohbE3vMYXTSxs8", RemoteE2E.base64UrlEncode(up))
        assertEquals("-f8kX67BAEqIa68a6yZE93i2vSjbTl1tfecXwIW4fgY", RemoteE2E.base64UrlEncode(down))
        assertEquals("63aa9fb056b58753", RemoteE2E.encodeHex(kidBytes))
        assertEquals("63aa9fb056b58753", RemoteE2E.keyFingerprint(testKey))
        assertNull(RemoteE2E.validateKey(testKey))
        assertEquals(testKey, RemoteE2E.normalizeKey("wmobile-e2e-v1:$testKey"))
        assertNotNull(RemoteE2E.validateKey("too-short"))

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
        assertTrue(
            RemoteE2E.decryptGcm(up, nonce, ct, aad).contentEquals(plaintext),
        )
    }

    @Test
    fun pairingPayloadRoundTripsAndAcceptsRawKey() {
        val uri = RemotePairing.encode(
            relayUrl = "https://relay.example.com/",
            deviceId = "pc",
            token = "relay-token",
            e2eKey = testKey,
        )
        assertTrue(uri.startsWith(RemotePairing.URI_PREFIX))
        val parsed = RemotePairing.parse(uri)
        assertNotNull(parsed)
        assertEquals("https://relay.example.com", parsed!!.relayUrl)
        assertEquals("pc", parsed.deviceId)
        assertEquals("relay-token", parsed.token)
        assertEquals(testKey, parsed.e2eKey)

        val raw = RemotePairing.parse(testKey)
        assertNotNull(raw)
        assertEquals(testKey, raw!!.e2eKey)
        assertNull(raw.relayUrl)
        assertNull(RemotePairing.parse("not-a-pairing-code"))
    }

    @Test
    fun hostCodecEncryptsDownlinkAndDecryptsUplinkWithReplayProtection() {
        val stateFile = temp.newFile("remote_e2e_state.json").toPath()
        val store = RemoteE2EStateStore(stateFile)
        val codec = RemoteHostE2ECodec(deviceId = "pc", e2eKey = testKey, stateStore = store)
        assertEquals("63aa9fb056b58753", codec.kid)

        val downlink = codec.encrypt(buildJsonObject { put("type", "event"); put("text", "绝密聊天内容") })
        assertEquals(1, downlink.size)
        val envelope = downlink.single()
        assertEquals("down", envelope["dir"]?.jsonPrimitive?.content)
        assertEquals("host", envelope["from"]?.jsonPrimitive?.content)
        assertEquals("pc", envelope["device"]?.jsonPrimitive?.content)
        assertFalse(envelope.toString().contains("绝密聊天内容"))

        val downKey = RemoteE2E.deriveKeys(testKey)!!.downKey
        val nonce = RemoteE2E.base64UrlDecode(envelope["nonce"]!!.jsonPrimitive.content)!!
        val aad = RemoteE2E.aad(
            alg = "A256GCM",
            kid = codec.kid,
            device = "pc",
            dir = "down",
            from = "host",
            seq = envelope["seq"]!!.jsonPrimitive.content.toLong(),
            msgId = envelope["msgId"]!!.jsonPrimitive.content,
            part = envelope["part"]!!.jsonPrimitive.content.toInt(),
            parts = envelope["parts"]!!.jsonPrimitive.content.toInt(),
            nonce = envelope["nonce"]!!.jsonPrimitive.content,
        )
        val plain = RemoteE2E.decryptGcm(
            downKey,
            nonce,
            RemoteE2E.base64UrlDecode(envelope["ct"]!!.jsonPrimitive.content)!!,
            aad,
        )
        assertTrue(String(plain, StandardCharsets.UTF_8).contains("绝密聊天内容"))
        // 持久化出站序号：新建 store/codec 后继续递增
        val nextStore = RemoteE2EStateStore(stateFile)
        val nextCodec = RemoteHostE2ECodec("pc", testKey, nextStore)
        val second = nextCodec.encrypt(buildJsonObject { put("type", "ping") }).single()
        assertTrue(second["seq"]!!.jsonPrimitive.content.toLong() > envelope["seq"]!!.jsonPrimitive.content.toLong())

        val upKey = RemoteE2E.deriveKeys(testKey)!!.upKey
        val clientId = "0123456789abcdef0123456789abcdef"
        fun phoneEnvelope(seq: Long, payload: String, part: Int = 0, parts: Int = 1, msgId: String = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"): JsonObject {
            val n = ByteArray(12) { (it + seq).toByte() }
            val nB64 = RemoteE2E.base64UrlEncode(n)
            val a = RemoteE2E.aad("A256GCM", codec.kid, "pc", "up", "phone:$clientId", seq, msgId, part, parts, nB64)
            val c = RemoteE2E.encryptGcm(upKey, n, payload.toByteArray(StandardCharsets.UTF_8), a)
            return buildJsonObject {
                put("e2e", 1)
                put("alg", "A256GCM")
                put("kid", codec.kid)
                put("device", "pc")
                put("dir", "up")
                put("from", "phone:$clientId")
                put("seq", seq)
                put("msgId", msgId)
                put("part", part)
                put("parts", parts)
                put("nonce", nB64)
                put("ct", RemoteE2E.base64UrlEncode(c))
            }
        }

        val first = codec.decrypt(phoneEnvelope(1, """{"type":"ping","id":"p1"}"""))
        assertTrue(first is RemoteE2EDecryptResult.Payload)
        assertEquals("p1", (first as RemoteE2EDecryptResult.Payload).payload["id"]?.jsonPrimitive?.content)
        // 重放同一 seq 被拒绝
        val replay = codec.decrypt(phoneEnvelope(1, """{"type":"ping","id":"p1"}"""))
        assertEquals(RemoteE2EDecryptResult.Ignored, replay)
        // 被篡改的密文
        val tampered = phoneEnvelope(2, """{"type":"ping","id":"p2"}""").toMutableMap()
        val ct = tampered["ct"]!!.jsonPrimitive.content
        tampered["ct"] = kotlinx.serialization.json.JsonPrimitive(ct.dropLast(2) + (if (ct.endsWith("AA")) "BB" else "AA"))
        assertEquals(RemoteE2EDecryptResult.Ignored, codec.decrypt(JsonObject(tampered)))
        // 错误 kid
        val wrongKeyCodec = RemoteHostE2ECodec("pc", RemoteE2E.generateKey(), store)
        assertTrue(wrongKeyCodec.decrypt(phoneEnvelope(3, """{"type":"ping"}""")) is RemoteE2EDecryptResult.KeyMismatch)
        // 旧版明文
        assertEquals(RemoteE2EDecryptResult.E2ERequired(null), codec.decrypt(buildJsonObject { put("type", "ping") }))

        // 分片解密
        val parts = phoneEnvelope(3, "{\"type\":\"event\",\"data\":\"part0-", part = 0, parts = 2, msgId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        val part2 = phoneEnvelope(4, "part1\"}", part = 1, parts = 2, msgId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        assertTrue(codec.decrypt(parts) is RemoteE2EDecryptResult.Incomplete)
        val combined = codec.decrypt(part2)
        assertTrue("combined=$combined", combined is RemoteE2EDecryptResult.Payload)
        assertTrue((combined as RemoteE2EDecryptResult.Payload).payload["data"]!!.jsonPrimitive.content.contains("part0-part1"))
    }

    @Test
    fun largePayloadIsChunkedAndQrPngGenerated() {
        val stateFile = temp.newFile("state2.json").toPath()
        val codec = RemoteHostE2ECodec("pc", testKey, RemoteE2EStateStore(stateFile))
        val largeText = "长文本内容😀".repeat(6000)
        val envelopes = codec.encrypt(buildJsonObject { put("type", "event"); put("text", largeText) })
        assertTrue(envelopes.size > 1)
        val msgIds = envelopes.map { it["msgId"]!!.jsonPrimitive.content }.toSet()
        assertEquals(1, msgIds.size)
        val parts = envelopes.map { it["part"]!!.jsonPrimitive.content.toInt() }
        assertEquals((0 until envelopes.size).toList(), parts)
        assertTrue(envelopes.all { it["parts"]!!.jsonPrimitive.content.toInt() == envelopes.size })
        assertTrue(envelopes.all { it.toString().toByteArray().size < 64 * 1024 })

        val png = RemoteQr.generatePngBytes(RemotePairing.encode("https://relay.example.com", "pc", "token", testKey), 320)
        assertNotNull(png)
        assertTrue(png!!.size > 500)
        assertNotEquals(0, png.size)
    }
}
