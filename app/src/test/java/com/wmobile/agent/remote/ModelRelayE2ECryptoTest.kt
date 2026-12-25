package com.wmobile.agent.remote

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

class ModelRelayE2ECryptoTest {
    private val rootKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
    private val expectedKid = "90c69600977230d1"
    private val rid = "00112233445566778899aabbccddeeff"

    @Test
    fun matchesKnownVector() {
        val keys = ModelRelayE2E.deriveKeys(rootKey)
        assertNotNull(keys)
        keys!!
        assertEquals(expectedKid, keys.kid)
        assertEquals(expectedKid, ModelRelayE2E.keyFingerprint(rootKey))
        assertNull(ModelRelayE2E.validateKey(rootKey))
        assertNull(ModelRelayE2E.validateKey("wmobile-model-e2e-v1:$rootKey"))
        assertNotNull(ModelRelayE2E.validateKey("not-a-valid-key"))
    }

    @Test
    fun knownVectorFrameAndAad() {
        val keys = ModelRelayE2E.deriveKeys(rootKey)!!
        val nonce = ByteArray(12) { it.toByte() }
        val nonceB64 = ModelRelayE2E.base64UrlEncode(nonce)
        assertEquals("AAECAwQFBgcICQoL", nonceB64)

        val aad = ModelRelayE2E.buildAad(
            kid = expectedKid,
            device = "pc",
            dir = "c2h",
            rid = rid,
            seq = 1,
            nonceB64 = nonceB64,
        )
        val expectedAad = "wmobile-model-e2e-v1\n" +
            "alg=A256GCM\n" +
            "kid=$expectedKid\n" +
            "device=pc\n" +
            "dir=c2h\n" +
            "rid=$rid\n" +
            "seq=1\n" +
            "nonce=$nonceB64"
        assertEquals(expectedAad, String(aad, StandardCharsets.UTF_8))
        assertFalse(String(aad, StandardCharsets.UTF_8).endsWith("\n"))

        val plaintext = byteArrayOf(1) + """{"type":"request","method":"GET","path":"/models"}"""
            .toByteArray(StandardCharsets.UTF_8)
        val frame = ModelRelayE2E.encryptFrame(
            keys = keys,
            dir = ModelRelayE2E.DIR_C2H,
            device = "pc",
            rid = rid,
            seq = 1,
            plaintext = plaintext,
            nonceOverride = nonce,
        )
        assertEquals(1, frame["v"]?.jsonPrimitive?.content?.toInt())
        assertEquals(expectedKid, frame["kid"]?.jsonPrimitive?.content)
        assertEquals(rid, frame["rid"]?.jsonPrimitive?.content)
        assertEquals(1L, frame["seq"]?.jsonPrimitive?.content?.toLong())
        assertEquals(nonceB64, frame["nonce"]?.jsonPrimitive?.content)
        assertEquals(
            "M-RnyXgcVZmIEPXzcoOrId5z457VsvLVBkpCLFmS-piKbEaziKvMGfvotS9nPFT4vcpurpjUrbZ0RLsraUsKtTrbGQ",
            frame["data"]?.jsonPrimitive?.content,
        )
        assertFalse(frame.toString().contains("/models"))

        val decrypted = ModelRelayE2E.decryptFrame(
            keys = keys,
            dir = ModelRelayE2E.DIR_C2H,
            device = "pc",
            expectedRid = rid,
            expectedSeq = 1,
            frame = frame,
        )
        assertArrayEquals(plaintext, decrypted)
        val parsed = ModelRelayE2E.parsePlaintext(decrypted)
        assertTrue(parsed is ModelRelayPlaintext.Control)
        assertEquals("request", (parsed as ModelRelayPlaintext.Control).control["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun encryptDecryptRoundTripAndRejectsBadBindings() {
        val keys = ModelRelayE2E.deriveKeys(rootKey)!!
        val plaintext = "你好，端到端".toByteArray(StandardCharsets.UTF_8)
        val frame = ModelRelayE2E.encryptFrame(
            keys = keys,
            dir = ModelRelayE2E.DIR_C2H,
            device = "pc",
            rid = rid,
            seq = 7,
            plaintext = plaintext,
        )
        assertArrayEquals(
            plaintext,
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", rid, 7, frame),
        )

        // h2c direction uses a different derived key and AAD direction.
        val h2cFrame = ModelRelayE2E.encryptFrame(
            keys = keys,
            dir = ModelRelayE2E.DIR_H2C,
            device = "pc",
            rid = rid,
            seq = 1,
            plaintext = plaintext,
        )
        assertArrayEquals(
            plaintext,
            ModelRelayE2E.decryptFrame(keys, "h2c", "pc", rid, 1, h2cFrame),
        )

        assertCryptoError("decrypt_failed") {
            ModelRelayE2E.decryptFrame(keys, "h2c", "pc", rid, 7, frame)
        }
        assertCryptoError("decrypt_failed") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "other", rid, 7, frame)
        }
        assertCryptoError("bad_rid") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", "b".repeat(32), 7, frame)
        }
        assertCryptoError("bad_seq") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", rid, 8, frame)
        }
        val otherKeys = ModelRelayE2E.deriveKeys(ModelRelayE2E.base64UrlEncode(ByteArray(32) { (it + 1).toByte() }))!!
        try {
            ModelRelayE2E.decryptFrame(otherKeys, "c2h", "pc", rid, 7, frame)
            fail("expected key mismatch")
        } catch (e: ModelRelayCryptoException) {
            assertEquals("key_mismatch", e.code)
            assertEquals(expectedKid, e.remoteKid)
        }
        val badVersion = buildJsonObject {
            frame.forEach { (key, value) -> put(key, value) }
            put("v", 2)
        }
        assertCryptoError("unsupported_version") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", rid, 7, badVersion)
        }
        val tamperedData = frame.toMutableMap().also { map ->
            val bytes = ModelRelayE2E.base64UrlDecode(frame["data"]!!.jsonPrimitive.content)!!
            bytes[0] = (bytes[0].toInt() xor 1).toByte()
            map["data"] = JsonPrimitive(ModelRelayE2E.base64UrlEncode(bytes))
        }
        assertCryptoError("decrypt_failed") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", rid, 7, kotlinx.serialization.json.JsonObject(tamperedData))
        }
        val badNonce = buildJsonObject {
            frame.forEach { (key, value) -> put(key, value) }
            put("nonce", "AAECAwQFBgcICQoL=")
        }
        assertCryptoError("invalid_nonce") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", rid, 7, badNonce)
        }
        val shortNonce = buildJsonObject {
            frame.forEach { (key, value) -> put(key, value) }
            put("nonce", "AAEC")
        }
        assertCryptoError("invalid_nonce") {
            ModelRelayE2E.decryptFrame(keys, "c2h", "pc", rid, 7, shortNonce)
        }
    }

    @Test
    fun keyValidationAndBase64UrlCanonicalization() {
        assertEquals(rootKey, ModelRelayE2E.normalizeKey("  wmobile-model-e2e-v1:$rootKey  "))
        assertNotNull(ModelRelayE2E.validateKey(""))
        assertNotNull(ModelRelayE2E.validateKey("short"))
        assertNotNull(ModelRelayE2E.validateKey("$rootKey="))
        assertNotNull(ModelRelayE2E.validateKey(ModelRelayE2E.base64UrlEncode(ByteArray(31))))
        assertNotNull(ModelRelayE2E.validateKey(ModelRelayE2E.base64UrlEncode(ByteArray(33))))
        assertNull(ModelRelayE2E.base64UrlDecode("AAECAwQFBgcICQoL="))
        assertNull(ModelRelayE2E.base64UrlDecode("AB"))
        assertNotNull(ModelRelayE2E.base64UrlDecode("AA"))
        assertTrue(ModelRelayE2E.RID_PATTERN.matches(ModelRelayE2E.randomRid()))
        assertEquals(32, ModelRelayE2E.randomRid().length)
        assertEquals(12, ModelRelayE2E.randomBytes(12).size)
    }

    @Test
    fun plaintextFramesRoundTripAndValidate() {
        val control = buildJsonObject {
            put("type", "response")
            put("status", 200)
            put("headers", buildJsonObject { put("content-type", "text/event-stream") })
        }
        val controlFrame = ModelRelayE2E.makeControlFrame(control)
        assertEquals(ModelRelayE2E.FT_CONTROL, controlFrame[0].toInt() and 0xFF)
        val parsedControl = ModelRelayE2E.parsePlaintext(controlFrame)
        assertTrue(parsedControl is ModelRelayPlaintext.Control)
        assertEquals(200L, (parsedControl as ModelRelayPlaintext.Control).control["status"]?.jsonPrimitive?.content?.toLong())

        val body = "data: hello\n\n".toByteArray(StandardCharsets.UTF_8)
        val bodyFrame = ModelRelayE2E.makeBodyFrame(ModelRelayE2E.FT_RESP_BODY, body)
        assertEquals(ModelRelayE2E.FT_RESP_BODY, bodyFrame[0].toInt() and 0xFF)
        val parsedBody = ModelRelayE2E.parsePlaintext(bodyFrame)
        assertTrue(parsedBody is ModelRelayPlaintext.Body)
        parsedBody as ModelRelayPlaintext.Body
        assertEquals(ModelRelayE2E.FT_RESP_BODY, parsedBody.type)
        assertArrayEquals(body, parsedBody.payload)

        val requestBodyFrame = ModelRelayE2E.makeBodyFrame(ModelRelayE2E.FT_REQ_BODY, ByteArray(0))
        val parsedEmptyBody = ModelRelayE2E.parsePlaintext(requestBodyFrame)
        assertEquals(ModelRelayE2E.FT_REQ_BODY, (parsedEmptyBody as ModelRelayPlaintext.Body).type)
        assertEquals(0, parsedEmptyBody.payload.size)

        assertCryptoError("invalid_frame") {
            ModelRelayE2E.parsePlaintext(ByteArray(0))
        }
        assertCryptoError("invalid_control") {
            ModelRelayE2E.parsePlaintext(byteArrayOf(1) + "not-json".toByteArray(StandardCharsets.UTF_8))
        }
        assertCryptoError("invalid_control") {
            ModelRelayE2E.parsePlaintext(byteArrayOf(1) + "[]".toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun assertCryptoError(expectedCode: String, block: () -> Unit) {
        try {
            block()
            fail("expected ModelRelayCryptoException($expectedCode)")
        } catch (e: ModelRelayCryptoException) {
            assertEquals(expectedCode, e.code)
        }
    }
}
