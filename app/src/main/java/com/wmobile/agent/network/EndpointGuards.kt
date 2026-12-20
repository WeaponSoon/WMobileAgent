package com.wmobile.agent.network

import com.wmobile.agent.domain.EndpointSecurityPolicy
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * 非模型供应商请求的明文保护：只允许本机地址（localhost / 127.0.0.0/8 / ::1）使用 HTTP。
 */
class LocalhostOnlyCleartextInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (!url.isHttps && !EndpointSecurityPolicy.isLocalHost(url.host)) {
            throw IOException("已拒绝 HTTP 明文连接：${url.host}（仅允许 HTTPS 或本机地址）")
        }
        return chain.proceed(request)
    }
}

/**
 * 模型供应商请求的明文拦截器：明文必须由供应商显式开启，且主机必须是本机/局域网地址。
 */
class ProviderEndpointInterceptor(
    private val allowCleartext: Boolean,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (!url.isHttps) {
            EndpointSecurityPolicy.providerCleartextError(url.host, allowCleartext)?.let { error ->
                throw IOException(error)
            }
            if (EndpointSecurityPolicy.isIpLiteralHost(url.host) &&
                !EndpointSecurityPolicy.isPrivateOrLocalHost(url.host)
            ) {
                throw IOException("HTTP 明文仅允许连接局域网或本机地址：${url.host} 不是局域网地址")
            }
        }
        return chain.proceed(request)
    }
}

/**
 * 仅允许解析到私网/本机地址的 DNS 包装器，用于防止明文 HTTP 通过主机名解析绕过限制或 DNS rebinding。
 */
class PrivateAddressOnlyDns(
    private val delegate: Dns,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = delegate.lookup(hostname)
        if (addresses.isEmpty()) {
            throw UnknownHostException("无法解析主机：$hostname")
        }
        if (!addresses.all { EndpointSecurityPolicy.isPrivateOrLocalAddress(it) }) {
            throw UnknownHostException("已拒绝明文 HTTP 连接：$hostname 解析到非局域网地址")
        }
        return addresses
    }
}

fun OkHttpClient.Builder.enforceLocalhostOnlyCleartext(): OkHttpClient.Builder =
    addInterceptor(LocalhostOnlyCleartextInterceptor())
        .addNetworkInterceptor(LocalhostOnlyCleartextInterceptor())

fun OkHttpClient.withProviderEndpointPolicy(
    allowCleartext: Boolean,
    restrictDns: Boolean,
): OkHttpClient {
    val builder = newBuilder()
        .addInterceptor(ProviderEndpointInterceptor(allowCleartext))
        .addNetworkInterceptor(ProviderEndpointInterceptor(allowCleartext))
        .followRedirects(false)
        .followSslRedirects(false)
    if (restrictDns) {
        val baseDns = dns
        builder.dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                PrivateAddressOnlyDns(baseDns).lookup(hostname)
        })
    }
    return builder.build()
}
