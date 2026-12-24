package com.wmobile.agent.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteAgentProtocolTest {
    @Test
    fun validatesRelayUrlAndDeviceId() {
        assertNull(validateRemoteRelayUrl("https://relay.example.com/"))
        assertNull(validateRemoteRelayUrl("http://10.0.2.2:8787"))
        assertNull(validateRemoteRelayUrl("http://localhost:8787"))
        assertNotNull(validateRemoteRelayUrl(""))
        assertNotNull(validateRemoteRelayUrl("ftp://relay.example.com"))
        assertNotNull(validateRemoteRelayUrl("http://8.8.8.8:8787"))

        assertNull(validateRemoteDeviceId("pc"))
        assertNull(validateRemoteDeviceId("family-pc_1"))
        assertNotNull(validateRemoteDeviceId(""))
        assertNotNull(validateRemoteDeviceId("bad device id"))
        assertEquals("https://relay.example.com", normalizeRemoteRelayUrl(" https://relay.example.com/ "))
    }

    @Test
    fun parsesPollResponseWithMessagesAndPresence() {
        val raw = """
            {
              "ok": true,
              "head": 5,
              "gap": false,
              "hostOnline": true,
              "messages": [
                {"seq": 4, "payload": {"type": "response", "id": "r1", "ok": true, "data": {"pong": true}}},
                {"seq": 5, "payload": {"type": "event", "event": "host", "data": {"deviceName": "PC"}}}
              ]
            }
        """.trimIndent()
        val parsed = RemoteAgentProtocol.parsePollResponse(raw)
        assertEquals(5L, parsed.head)
        assertFalse(parsed.gap)
        assertTrue(parsed.hostOnline)
        assertEquals(2, parsed.messages.size)
        assertEquals(4L, parsed.messages[0].seq)
        assertEquals("response", parsed.messages[0].payload["type"]?.toString()?.trim('"'))
        assertEquals("host", parsed.messages[1].payload["event"]?.toString()?.trim('"'))
    }

    @Test
    fun parsesSessionsMetaAndMessages() {
        val sessions = RemoteAgentProtocol.parseSessionsData(
            Json.parseToJsonElement(
                """
                {
                  "sessions": [
                    {"id": "s1", "title": "测试会话", "workspaceId": "w1", "modelId": "m1",
                     "archived": false, "createdAt": 100, "updatedAt": 200}
                  ],
                  "activeSessionIds": ["s1"]
                }
                """.trimIndent(),
            ).jsonObject,
        )
        assertEquals(1, sessions.sessions.size)
        assertEquals("测试会话", sessions.sessions[0].title)
        assertEquals(setOf("s1"), sessions.activeSessionIds)

        val meta = RemoteAgentProtocol.parseMetaData(
            Json.parseToJsonElement(
                """
                {
                  "workspaces": [{"id": "w1", "name": "项目"}],
                  "models": [{"id": "m1", "displayName": "Mock", "remoteId": "mock-model", "providerId": "p1"}],
                  "defaultModelId": "m1"
                }
                """.trimIndent(),
            ).jsonObject,
        )
        assertEquals("项目", meta.workspaces[0].name)
        assertEquals("Mock", meta.models[0].displayName)
        assertEquals("m1", meta.defaultModelId)

        val messages = RemoteAgentProtocol.parseMessagesData(
            Json.parseToJsonElement(
                """
                {
                  "messages": [
                    {"id": 1, "role": "USER", "content": "你好", "status": "COMPLETE", "createdAt": 10},
                    {"id": 2, "role": "ASSISTANT", "content": "回复", "reasoning": "思考",
                     "toolCalls": [{"name": "execute_command", "argumentsJson": "{\"command\":\"pwd\"}"}],
                     "status": "STREAMING", "createdAt": 11},
                    {"id": 3, "role": "TOOL", "toolName": "execute_command", "content": "结果", "status": "COMPLETE", "createdAt": 12}
                  ],
                  "active": true
                }
                """.trimIndent(),
            ).jsonObject,
        )
        assertTrue(messages.active)
        assertEquals(3, messages.messages.size)
        assertEquals("USER", messages.messages[0].role)
        assertEquals("思考", messages.messages[1].reasoning)
        assertEquals("execute_command", messages.messages[1].toolCalls[0].name)
        assertEquals("execute_command", messages.messages[2].toolName)
    }
}
