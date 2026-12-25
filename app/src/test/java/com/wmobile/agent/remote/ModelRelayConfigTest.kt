package com.wmobile.agent.remote

import com.wmobile.agent.domain.ApiProtocol
import com.wmobile.agent.domain.ProviderConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelRelayConfigTest {
    private val rootKey = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"

    private fun provider(
        protocol: ApiProtocol = ApiProtocol.OPENAI,
        baseUrl: String = "https://43.139.27.70:18789",
        modelsUrl: String = "",
        apiKey: String = "client-token",
        allowCleartext: Boolean = false,
        e2eEnabled: Boolean = true,
        e2eKey: String = rootKey,
        deviceId: String = "pc",
    ) = ProviderConfig(
        id = "relay",
        name = "Mac 模型",
        protocol = protocol,
        baseUrl = baseUrl,
        modelsUrl = modelsUrl,
        apiKey = apiKey,
        allowCleartext = allowCleartext,
        e2eRelayEnabled = e2eEnabled,
        e2eRelayKey = e2eKey,
        e2eRelayDeviceId = deviceId,
    )

    @Test
    fun relayBaseUrlStripsTrailingSlashAndV1() {
        assertEquals("https://43.139.27.70:18789", ModelRelayConfig.relayBaseUrl("https://43.139.27.70:18789"))
        assertEquals("https://43.139.27.70:18789", ModelRelayConfig.relayBaseUrl("https://43.139.27.70:18789/"))
        assertEquals("https://43.139.27.70:18789", ModelRelayConfig.relayBaseUrl("https://43.139.27.70:18789/v1"))
        assertEquals("https://43.139.27.70:18789", ModelRelayConfig.relayBaseUrl("https://43.139.27.70:18789/v1/"))
        assertEquals("https://example.com/api", ModelRelayConfig.relayBaseUrl("https://example.com/api/v1/"))
        assertEquals("https://example.com/v1x", ModelRelayConfig.relayBaseUrl("https://example.com/v1x/"))
    }

    @Test
    fun validateE2eProviderRules() {
        assertNull(ModelRelayConfig.validate(provider()))
        assertNull(ModelRelayConfig.validateForSave(provider()))

        assertNull(ModelRelayConfig.validate(provider(e2eEnabled = false, baseUrl = "", modelsUrl = "")))
        val disabled = provider(e2eEnabled = false, baseUrl = "https://api.example.com/v1", modelsUrl = "")
        assertEquals("请输入 Models URL", ModelRelayConfig.validateForSave(disabled))

        assertEquals(
            ModelRelayConfig.PROTOCOL_ERROR_MESSAGE,
            ModelRelayConfig.validate(provider(protocol = ApiProtocol.ANTHROPIC)),
        )
        assertEquals(
            ModelRelayConfig.TOKEN_REQUIRED_MESSAGE,
            ModelRelayConfig.validate(provider(apiKey = "   ")),
        )
        assertNotNull(ModelRelayConfig.validate(provider(baseUrl = "")))
        assertTrue(ModelRelayConfig.validate(provider(baseUrl = "not-a-url"))!!.contains("中转服务器地址"))

        val httpPublic = provider(baseUrl = "http://8.8.8.8:18789", allowCleartext = false)
        assertTrue(ModelRelayConfig.validate(httpPublic)!!.contains("HTTP"))
        assertNotNull(ModelRelayConfig.validate(httpPublic.copy(allowCleartext = true)))
        assertNull(
            ModelRelayConfig.validate(
                provider(baseUrl = "http://192.168.1.8:18789", allowCleartext = true),
            ),
        )
        assertNotNull(
            ModelRelayConfig.validate(
                provider(baseUrl = "http://192.168.1.8:18789", allowCleartext = false),
            ),
        )

        assertNotNull(ModelRelayConfig.validate(provider(e2eKey = "")))
        assertNotNull(ModelRelayConfig.validate(provider(e2eKey = "invalid")))
        assertNull(ModelRelayConfig.validate(provider(e2eKey = "wmobile-model-e2e-v1:$rootKey")))

        assertEquals(
            ModelRelayConfig.DEVICE_ERROR_MESSAGE,
            ModelRelayConfig.validate(provider(deviceId = "")),
        )
        assertEquals(
            ModelRelayConfig.DEVICE_ERROR_MESSAGE,
            ModelRelayConfig.validate(provider(deviceId = "bad device")),
        )
        assertEquals(
            ModelRelayConfig.DEVICE_ERROR_MESSAGE,
            ModelRelayConfig.validate(provider(deviceId = "a".repeat(65))),
        )
        assertNull(ModelRelayConfig.validate(provider(deviceId = "pc-1_2.3")))
    }

    @Test
    fun normalizeAutoFillsModelsUrlAndCleansFields() {
        val normalized = ModelRelayConfig.normalize(
            provider(
                baseUrl = "  https://relay.example.com/v1/  ",
                modelsUrl = "",
                apiKey = "  token  ",
                e2eKey = "  wmobile-model-e2e-v1:$rootKey  ",
                deviceId = "  pc  ",
            ),
        )
        assertEquals("https://relay.example.com/v1/", normalized.baseUrl)
        assertEquals("https://relay.example.com/v1/models", normalized.modelsUrl)
        assertEquals("token", normalized.apiKey)
        assertEquals(rootKey, normalized.e2eRelayKey)
        assertEquals("pc", normalized.e2eRelayDeviceId)
        assertNull(ModelRelayConfig.validateForSave(normalized))

        val legacy = ModelRelayConfig.normalize(
            ProviderConfig(
                id = "legacy",
                name = "Legacy",
                protocol = ApiProtocol.OPENAI,
                baseUrl = "https://api.example.com/v1",
                modelsUrl = "https://api.example.com/v1/models",
                e2eRelayEnabled = false,
            ),
        )
        assertEquals("https://api.example.com/v1/models", legacy.modelsUrl)
        assertEquals("pc", legacy.e2eRelayDeviceId)
    }

    @Test
    fun pairingQrParserParsesMacHostPairingUri() {
        val uri = "wmobile-model://connect?url=https%3A%2F%2F43.139.27.70%3A18789%2Fv1" +
            "&device=pc&token=tok%2B123&key=wmobile-model-e2e-v1%3A$rootKey"
        val parsed = ModelRelayPairing.parse(uri)
        assertNotNull(parsed)
        assertEquals("https://43.139.27.70:18789/v1", parsed!!.relayUrl)
        assertEquals("pc", parsed.deviceId)
        assertEquals("tok+123", parsed.token)
        assertEquals(rootKey, parsed.e2eKey)

        val raw = ModelRelayPairing.parse("  $rootKey  ")
        assertNotNull(raw)
        assertEquals(rootKey, raw!!.e2eKey)
        assertNull(raw.relayUrl)
        assertNull(raw.deviceId)
        assertNull(raw.token)

        assertNull(ModelRelayPairing.parse("wmobile-model://connect?url=https%3A%2F%2Frelay.example.com&key=bad"))
        assertNull(ModelRelayPairing.parse("invalid"))
        assertNull(ModelRelayPairing.parse(""))
    }
}
