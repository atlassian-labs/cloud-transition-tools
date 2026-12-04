package com.atlassian.ctt.proxy

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.swagger.v3.oas.annotations.Hidden
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import mu.KotlinLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.io.IOException
import java.io.InputStream
import java.net.http.HttpResponse

/*
 * CTT edge proxy: a reverse proxy for Jira DC REST requests.
 *
 * A caller sends exactly the request it used to send to Jira DC, with only the base URL changed:
 *   GET https://jira.example.com/rest/api/2/issue/10001
 *   GET https://<ctt-host>/ctt/proxy/rest/api/2/issue/10001
 *
 * For each request the proxy:
 *   1. checks the optional X-CTT-Api-Key header
 *   2. translates server IDs in the path, query and JSON body to cloud IDs (existing CTT services)
 *   3. replaces the caller's credentials with the Jira Cloud credentials from the environment
 *   4. forwards the request to Jira Cloud and streams the status, headers and body back unchanged
 *
 * Response bodies are not translated: IDs in responses are cloud IDs.
 */
@Hidden
@RestController
@ConditionalOnProperty(prefix = "ctt.proxy", name = ["enabled"], havingValue = "true")
class EdgeProxyController(
    private val settings: EdgeProxySettings,
    private val inboundAuth: InboundApiKeyAuthenticator,
    private val credentials: CloudCredentials,
    private val translator: ProxyRequestTranslator,
    private val forwarder: CloudForwarder,
) {
    private val logger = KotlinLogging.logger(this::class.java.name)
    private val objectMapper = jacksonObjectMapper()

    @RequestMapping("\${ctt.proxy.pathPrefix:${EdgeProxyConfig.DEFAULT_PATH_PREFIX}}/rest/**")
    fun proxy(
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val startedAt = System.nanoTime()
        val path = proxiedPath(request)
        val outcome =
            try {
                authenticate(request)
                val body = readBody(request)
                val cloudRequest = translator.translate(path, request.queryString, request.contentType, body)
                val upstream = forwarder.forward(request.method, cloudRequest, upstreamHeaders(request))
                writeUpstreamResponse(upstream, cloudRequest, response)
                val unmapped = cloudRequest.unmappedIds.size
                "${upstream.statusCode()} (translated=${cloudRequest.translated}" +
                    (if (unmapped > 0) ", unmapped=$unmapped)" else ")")
            } catch (e: ProxyException) {
                writeError(e, response)
                "${e.status} ${e.code} (not forwarded: ${e.message})"
            }
        logger.info { "${request.method} $path -> $outcome in ${(System.nanoTime() - startedAt) / NANOS_PER_MS} ms" }
    }

    // Path as the caller would have sent it to Jira DC, still URL-encoded: /rest/api/2/...
    private fun proxiedPath(request: HttpServletRequest): String =
        request.requestURI.removePrefix(request.contextPath).removePrefix(settings.pathPrefix)

    private fun authenticate(request: HttpServletRequest) {
        if (!inboundAuth.isAuthorised(request.getHeader(InboundApiKeyAuthenticator.HEADER))) {
            throw ProxyException(
                ProxyErrorCode.CTT_UNAUTHORIZED,
                "Missing or invalid ${InboundApiKeyAuthenticator.HEADER} header",
            )
        }
    }

    private fun readBody(request: HttpServletRequest): ByteArray {
        val limit = settings.maxRequestBodyBytes
        val body = request.inputStream.readNBytes(limit + 1)
        if (body.size > limit) {
            throw ProxyException(ProxyErrorCode.CTT_BODY_TOO_LARGE, "Request body is larger than $limit bytes")
        }
        return body
    }

    private fun upstreamHeaders(request: HttpServletRequest): List<Pair<String, String>> =
        ProxyHeaders.upstreamRequestHeaders(request) + ("Authorization" to credentials.authorizationHeader())

    private fun writeUpstreamResponse(
        upstream: HttpResponse<InputStream>,
        cloudRequest: ProxyRequest,
        response: HttpServletResponse,
    ) {
        response.status = upstream.statusCode()
        upstream.headers().map().forEach { (name, values) ->
            if (ProxyHeaders.isReturnedDownstream(name)) {
                values.forEach { response.addHeader(name, it) }
            }
        }
        response.setHeader(ProxyHeaders.TRANSLATED, cloudRequest.translated.toString())
        val unmapped = cloudRequest.unmappedIds
        if (unmapped.isNotEmpty()) {
            val listed = unmapped.take(MAX_UNMAPPED_IN_HEADER).map { "${it.entityType}/${it.serverId}" }
            val truncated = if (unmapped.size > MAX_UNMAPPED_IN_HEADER) listOf("...") else emptyList()
            response.setHeader(ProxyHeaders.UNMAPPED, (listed + truncated).joinToString())
            response.setHeader(ProxyHeaders.UNMAPPED_COUNT, unmapped.size.toString())
        }

        try {
            upstream.body().use { it.transferTo(response.outputStream) }
        } catch (e: IOException) {
            // The response is already committed; nothing more can be sent to the caller.
            logger.warn(e) { "Response stream from Jira Cloud was interrupted" }
        }
    }

    private fun writeError(
        e: ProxyException,
        response: HttpServletResponse,
    ) {
        response.status = e.status
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        response.setHeader(ProxyHeaders.ERROR, e.code.name)
        e.retryAfterSeconds?.let { response.setHeader(ProxyHeaders.RETRY_AFTER, it.toString()) }
        // Same shape as Jira's own error responses, so existing clients can parse it, plus CTT details.
        val details = mutableMapOf<String, Any>("errorCode" to e.code.name)
        if (e.unmappedIds.isNotEmpty()) details["unmappedIds"] = e.unmappedIds
        val error =
            mapOf(
                "errorMessages" to listOf(e.message),
                "errors" to emptyMap<String, String>(),
                "ctt" to details,
            )
        response.outputStream.write(objectMapper.writeValueAsBytes(error))
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
        const val MAX_UNMAPPED_IN_HEADER = 20
    }
}
