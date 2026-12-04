package com.atlassian.ctt.proxy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import java.time.Duration
import java.util.Base64

class EdgeProxyConfigTest {
    private fun settings(
        serverBaseURL: String = "https://jira.example.com",
        cloudApiURL: String = "",
        pathPrefix: String = "/proxy",
    ) = EdgeProxySettings(
        serverBaseURL = serverBaseURL,
        cloudURL = "https://example.atlassian.net",
        cloudApiURL = cloudApiURL,
        pathPrefix = pathPrefix,
        limits = EdgeProxyLimits(Duration.ofSeconds(1), Duration.ofSeconds(1), 1024),
    )

    @Test
    fun `basic credentials are built from email and API token`() {
        val credentials = CloudCredentials.of(null, "svc@example.com", "token", null)
        val expected = "Basic " + Base64.getEncoder().encodeToString("svc@example.com:token".toByteArray())
        assertEquals(CloudCredentials.Scheme.BASIC, credentials.scheme)
        assertEquals(expected, credentials.authorizationHeader())
    }

    @Test
    fun `bearer credentials are used when a bearer token is set`() {
        val credentials = CloudCredentials.of("", "", "", "service-account-token")
        assertEquals(CloudCredentials.Scheme.BEARER, credentials.scheme)
        assertEquals("Bearer service-account-token", credentials.authorizationHeader())
    }

    @Test
    fun `a full auth header from a variable is used as is`() {
        val basic = CloudCredentials.of("Basic c3ZjQGV4YW1wbGUuY29tOnRva2Vu", null, null, null)
        assertEquals(CloudCredentials.Scheme.BASIC, basic.scheme)
        assertEquals("Basic c3ZjQGV4YW1wbGUuY29tOnRva2Vu", basic.authorizationHeader())

        val bearer = CloudCredentials.of("  bearer abc.def  ", null, null, null)
        assertEquals(CloudCredentials.Scheme.BEARER, bearer.scheme)
        assertEquals("bearer abc.def", bearer.authorizationHeader())
    }

    @Test
    fun `an auth header without a scheme or value is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { CloudCredentials.of("c3ZjOnRva2Vu", null, null, null) }
        assertThrows(IllegalArgumentException::class.java) { CloudCredentials.of("Bearer ", null, null, null) }
        assertThrows(IllegalArgumentException::class.java) { CloudCredentials.of("Digest abc", null, null, null) }
    }

    @Test
    fun `tokens with spaces or control characters are rejected`() {
        listOf("Bearer abc def", "Bearer abc\r\nX-Injected: 1", "Basic abc\tdef").forEach { header ->
            assertThrows(
                IllegalArgumentException::class.java,
                { CloudCredentials.of(header, null, null, null) },
                header,
            )
        }
        listOf("abc def", "abc\ndef", "abc\u0000def").forEach { token ->
            assertThrows(IllegalArgumentException::class.java, { CloudCredentials.of(null, null, null, token) }, token)
        }
    }

    @Test
    fun `credentials are required and must not be ambiguous`() {
        assertThrows(IllegalArgumentException::class.java) { CloudCredentials.of(null, null, null, null) }
        assertThrows(IllegalArgumentException::class.java) { CloudCredentials.of(null, "svc@example.com", "", null) }
        assertThrows(IllegalArgumentException::class.java) {
            CloudCredentials.of(null, "svc@example.com", "token", "bearer")
        }
        assertThrows(IllegalArgumentException::class.java) {
            CloudCredentials.of("Bearer abc", "svc@example.com", "token", null)
        }
    }

    @Test
    fun `credentials never appear in toString`() {
        val text = CloudCredentials.of(null, "svc@example.com", "super-secret", null).toString()
        assertFalse(text.contains("super-secret"))
        assertFalse(text.contains("svc@example.com"))
    }

    @Test
    fun `the cloud URL can be a bare host name`() {
        assertEquals("https://your-site.atlassian.net", settings().copyWithCloud("your-site.atlassian.net"))
        assertEquals("http://127.0.0.1:18081", settings(cloudApiURL = "http://127.0.0.1:18081/").cloudApiURL)
        assertEquals("https://jira.example.com", settings(serverBaseURL = "jira.example.com").serverBaseURL)
    }

    private fun EdgeProxySettings.copyWithCloud(cloudURL: String): String =
        EdgeProxySettings(serverBaseURL, cloudURL, "", pathPrefix, limits).cloudApiURL

    @Test
    fun `API key authenticator`() {
        assertTrue(InboundApiKeyAuthenticator(null).isAuthorised(null))
        assertFalse(InboundApiKeyAuthenticator("  ").enabled)

        val authenticator = InboundApiKeyAuthenticator("key")
        assertTrue(authenticator.enabled)
        assertTrue(authenticator.isAuthorised("key"))
        assertFalse(authenticator.isAuthorised("other"))
        assertFalse(authenticator.isAuthorised(null))
        assertFalse(authenticator.toString().contains("key="))
    }

    @Test
    fun `proxy refuses to start without an API key unless unauthenticated access is explicitly allowed`() {
        val config = EdgeProxyConfig()
        assertThrows(IllegalStateException::class.java) { config.inboundApiKeyAuthenticator() }

        config.allowUnauthenticated = true
        assertFalse(config.inboundApiKeyAuthenticator().enabled)

        config.allowUnauthenticated = false
        config.proxyApiKey = "key"
        assertTrue(config.inboundApiKeyAuthenticator().enabled)
    }

    @Test
    fun `settings normalise URLs and default the upstream to the cloud URL`() {
        val settings = settings(serverBaseURL = "https://jira.example.com/", pathPrefix = "/proxy/")
        assertEquals("https://jira.example.com", settings.serverBaseURL)
        assertEquals("https://example.atlassian.net", settings.cloudApiURL)
        assertEquals("/proxy", settings.pathPrefix)
        assertEquals("", settings(pathPrefix = "").pathPrefix)
        assertEquals(
            "https://api.atlassian.com/ex/jira/abc",
            settings(cloudApiURL = "https://api.atlassian.com/ex/jira/abc/").cloudApiURL,
        )
    }

    @Test
    fun `settings reject invalid values`() {
        assertThrows(IllegalArgumentException::class.java) { settings(serverBaseURL = "") }
        assertThrows(IllegalArgumentException::class.java) { settings(serverBaseURL = "https://jira.example.com/jira") }
        assertThrows(IllegalArgumentException::class.java) { settings(cloudApiURL = "not a url") }
        assertThrows(IllegalArgumentException::class.java) { settings(pathPrefix = "proxy") }
        assertThrows(IllegalArgumentException::class.java) {
            EdgeProxyLimits(Duration.ZERO, Duration.ofSeconds(1), 1024)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EdgeProxyLimits(Duration.ofSeconds(1), Duration.ofSeconds(1), 0)
        }
    }

    @Test
    fun `unmapped ID policy is parsed and defaults to reject`() {
        assertEquals(UnmappedIdPolicy.REJECT, settings().unmappedIdPolicy)
        assertEquals(UnmappedIdPolicy.REJECT, UnmappedIdPolicy.parse("reject"))
        assertEquals(UnmappedIdPolicy.PASSTHROUGH, UnmappedIdPolicy.parse(" Passthrough "))
        assertThrows(IllegalArgumentException::class.java) { UnmappedIdPolicy.parse("ignore") }
    }

    @Test
    fun `hop-by-hop and sensitive request headers are not forwarded`() {
        val request = MockHttpServletRequest()
        request.addHeader("Connection", "keep-alive, X-Custom-Hop")
        request.addHeader("X-Custom-Hop", "1")
        request.addHeader("Authorization", "Bearer dc-pat")
        request.addHeader("Host", "jira.example.com")
        request.addHeader("Accept", "application/json")
        request.addHeader("Accept", "text/plain")
        request.addHeader("X-Atlassian-Token", "no-check")

        val forwarded = ProxyHeaders.upstreamRequestHeaders(request)

        assertEquals(
            listOf("Accept" to "application/json", "Accept" to "text/plain", "X-Atlassian-Token" to "no-check"),
            forwarded,
        )
        assertTrue(ProxyHeaders.isReturnedDownstream("Content-Type"))
        assertFalse(ProxyHeaders.isReturnedDownstream("Transfer-Encoding"))
        assertFalse(ProxyHeaders.isReturnedDownstream("content-length"))
    }
}
