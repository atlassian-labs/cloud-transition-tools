package com.atlassian.ctt.proxy

import java.io.IOException
import java.io.InputStream
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

/*
 * Sends a translated request to Jira Cloud with the JDK HTTP client.
 * Redirects are not followed (3xx responses go back to the caller) and requests are never retried,
 * because most write operations are not idempotent.
 */
class CloudForwarder(
    private val client: HttpClient,
    private val requestTimeout: Duration,
) {
    fun forward(
        method: String,
        request: ProxyRequest,
        headers: List<Pair<String, String>>,
    ): HttpResponse<InputStream> {
        val body =
            if (request.body.isEmpty()) {
                HttpRequest.BodyPublishers.noBody()
            } else {
                HttpRequest.BodyPublishers.ofByteArray(request.body)
            }
        val builder = HttpRequest.newBuilder(request.uri).timeout(requestTimeout).method(method, body)
        headers.forEach { (name, value) -> builder.header(name, value) }

        return runCatching { client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream()) }
            .getOrElse { throw toProxyException(it) }
    }

    private fun toProxyException(e: Throwable): Throwable =
        when (e) {
            is HttpTimeoutException ->
                ProxyException(ProxyErrorCode.CTT_CLOUD_TIMEOUT, "Jira Cloud did not respond in time", e)
            is InterruptedException -> {
                Thread.currentThread().interrupt()
                ProxyException(ProxyErrorCode.CTT_CLOUD_UNREACHABLE, "Interrupted while calling Jira Cloud", e)
            }
            is IOException ->
                ProxyException(ProxyErrorCode.CTT_CLOUD_UNREACHABLE, "Could not reach Jira Cloud: ${e.message}", e)
            else -> e
        }

    companion object {
        fun httpClient(connectTimeout: Duration): HttpClient =
            HttpClient
                .newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
                .build()
    }
}
