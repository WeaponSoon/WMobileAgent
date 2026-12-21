package com.wmobile.agent.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.InetAddress

class EndpointSecurityPolicyTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)

    @Test
    fun privateIpv4RangesAreAllowed() {
        listOf(
            "127.0.0.1",
            "10.0.2.2",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.1.10",
            "100.64.0.1",
            "100.127.255.254",
            "169.254.1.1",
        ).forEach { host ->
            assertTrue("expected private: $host", EndpointSecurityPolicy.isPrivateOrLocalHost(host))
        }
    }

    @Test
    fun publicAndSpecialIpv4RangesAreRejected() {
        listOf(
            "8.8.8.8",
            "172.15.255.255",
            "172.32.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "255.255.255.255",
            "169.253.1.1",
        ).forEach { host ->
            assertFalse("expected non-private: $host", EndpointSecurityPolicy.isPrivateOrLocalHost(host))
        }
    }

    @Test
    fun localhostAndLoopbackAreLocal() {
        listOf("localhost", "LOCALHOST.", "127.0.0.1", "127.1.2.3", "::1", "[::1]").forEach { host ->
            assertTrue("expected loopback: $host", EndpointSecurityPolicy.isLocalHost(host))
        }
        assertFalse(EndpointSecurityPolicy.isLocalHost("192.168.1.10"))
        assertFalse(EndpointSecurityPolicy.isLocalHost("example.com"))
    }

    @Test
    fun ipv6PrivateRangesAreAllowed() {
        listOf(
            "::1",
            "fc00::1",
            "fd12:3456::1",
            "fe80::1",
            "::ffff:192.168.1.10",
        ).forEach { host ->
            assertTrue("expected private ipv6: $host", EndpointSecurityPolicy.isPrivateOrLocalHost(host))
        }
        listOf(
            "2001:4860:4860::8888",
            "::",
            "ff02::1",
            "::ffff:8.8.8.8",
        ).forEach { host ->
            assertFalse("expected non-private ipv6: $host", EndpointSecurityPolicy.isPrivateOrLocalHost(host))
        }
    }

    @Test
    fun providerHttpRequiresExplicitOptIn() {
        assertNotNull(
            EndpointSecurityPolicy.validateProviderEndpoint("http://192.168.1.10:8000/v1", allowCleartext = false),
        )
        assertNull(
            EndpointSecurityPolicy.validateProviderEndpoint("http://192.168.1.10:8000/v1", allowCleartext = true),
        )
        assertNull(
            EndpointSecurityPolicy.validateProviderEndpoint("https://api.example.com/v1", allowCleartext = false),
        )
    }

    @Test
    fun providerHttpRejectsPublicAddressEvenWhenOptedIn() {
        assertNotNull(
            EndpointSecurityPolicy.validateProviderEndpoint("http://8.8.8.8/v1", allowCleartext = true),
        )
        assertNotNull(
            EndpointSecurityPolicy.validateProviderEndpoint("http://[2001:4860:4860::8888]/v1", allowCleartext = true),
        )
    }

    @Test
    fun providerHttpHostnameIsCheckedAtRuntimeByDnsPolicy() {
        // Hostnames are syntax-valid at save time; PrivateAddressOnlyDns rejects public resolution at runtime.
        assertNull(
            EndpointSecurityPolicy.validateProviderEndpoint("http://model.lan:8000/v1", allowCleartext = true),
        )
        assertNotNull(
            EndpointSecurityPolicy.validateProviderEndpoint("http://model.lan:8000/v1", allowCleartext = false),
        )
    }

    @Test
    fun serviceEndpointsAllowOnlyHttpsOrLocalhostHttp() {
        assertNull(EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint("https://api.deepseek.com/v1/tools/search"))
        assertNull(EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint("http://127.0.0.1:8000/v1"))
        assertNull(EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint("http://localhost:8000/v1"))
        assertNotNull(EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint("http://192.168.1.10:8000/v1"))
        assertNotNull(EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint("http://api.deepseek.com/v1"))
        assertNotNull(EndpointSecurityPolicy.validateHttpsOrLocalhostEndpoint("not-a-url"))
    }

    @Test
    fun addressObjectClassificationMatchesHostClassification() {
        fun address(host: String): InetAddress = InetAddress.getByName(host)
        assertTrue(EndpointSecurityPolicy.isPrivateOrLocalAddress(address("192.168.1.1")))
        assertTrue(EndpointSecurityPolicy.isPrivateOrLocalAddress(address("10.0.0.1")))
        assertTrue(EndpointSecurityPolicy.isPrivateOrLocalAddress(address("::1")))
        assertFalse(EndpointSecurityPolicy.isPrivateOrLocalAddress(address("8.8.8.8")))
        assertFalse(EndpointSecurityPolicy.isPrivateOrLocalAddress(address("2001:4860:4860::8888")))
    }

    @Test
    fun invalidAndNonHttpUrlsAreRejected() {
        listOf("", "ftp://example.com", "javascript:alert(1)", "http://", "http://bad host").forEach { url ->
            assertNotNull(
                "expected invalid: $url",
                EndpointSecurityPolicy.validateProviderEndpoint(url, allowCleartext = true),
            )
        }
        assertEquals(
            "请输入 API 地址",
            EndpointSecurityPolicy.validateProviderEndpoint("", allowCleartext = false),
        )
    }
}
