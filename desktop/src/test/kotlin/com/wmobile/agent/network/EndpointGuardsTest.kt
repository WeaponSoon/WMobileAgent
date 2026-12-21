package com.wmobile.agent.network

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.net.InetAddress
import java.net.UnknownHostException

class EndpointGuardsTest {
    @get:Rule
    val testTimeout: Timeout = Timeout.seconds(120)
    private fun fakeDns(vararg hosts: String): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = hosts.map { InetAddress.getByName(it) }
    }

    @Test
    fun privateAddressOnlyDnsAllowsPrivateResolution() {
        val dns = PrivateAddressOnlyDns(fakeDns("127.0.0.1", "192.168.1.20"))
        assertEquals(2, dns.lookup("model.lan").size)
    }

    @Test
    fun privateAddressOnlyDnsRejectsPublicResolution() {
        val dns = PrivateAddressOnlyDns(fakeDns("192.168.1.20", "8.8.8.8"))
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("model.example.com")
        }
    }

    @Test
    fun privateAddressOnlyDnsRejectsEmptyResolution() {
        val dns = PrivateAddressOnlyDns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = emptyList()
        })
        assertThrows(UnknownHostException::class.java) {
            dns.lookup("missing.lan")
        }
    }
}
