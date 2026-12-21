package com.wmobile.agent.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebFetchRenderPolicyTest {
    @Test
    fun allowsHttpsAndLoopbackHttpOnly() {
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("https://example.com/page"))
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("http://127.0.0.1:8080/index.html"))
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("http://localhost:5173/"))
        assertTrue(WebFetchRenderPolicy.isHttpUrlAllowed("http://[::1]:8080/test"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("http://example.com/"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("http://10.0.2.2:8080/"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("http://192.168.1.10/"))
    }

    @Test
    fun rejectsCredentialsAndNonHttpSchemes() {
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("https://user:pass@example.com/"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("file:///etc/hosts"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("javascript:alert(1)"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("data:text/html,hello"))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed(null))
        assertFalse(WebFetchRenderPolicy.isHttpUrlAllowed("not a url"))
    }

    @Test
    fun subresourcesAllowSafeSchemesAndBlockLocalFiles() {
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("https://cdn.example.com/app.js"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("http://127.0.0.1:8080/texture.png"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("data:image/png;base64,AAAA"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("blob:https://example.com/id"))
        assertTrue(WebFetchRenderPolicy.isSubresourceAllowed("about:blank"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("http://10.0.2.2:8080/blocked.png"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("http://example.com/a.js"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("file:///etc/hosts"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("content://provider/file"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("javascript:alert(1)"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed("ws://127.0.0.1:8080/socket"))
        assertFalse(WebFetchRenderPolicy.isSubresourceAllowed(null))
    }
}
