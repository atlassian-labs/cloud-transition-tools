package com.atlassian.ctt.proxy

import com.atlassian.ctt.service.APISanitisationService
import com.atlassian.ctt.service.URLSanitisationService
import com.atlassian.ctt.service.UnmappedId
import com.atlassian.ctt.service.UnmappedIdTracker
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import mu.KotlinLogging
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpServerErrorException
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException

// A request ready to be sent to Jira Cloud.
class ProxyRequest(
    val uri: URI,
    val body: ByteArray,
    val translated: Boolean,
    // Server IDs forwarded untranslated; only non-empty with ctt.proxy.unmappedIds=passthrough
    val unmappedIds: Set<UnmappedId> = emptySet(),
)

/*
 * Turns an incoming Jira DC request into the equivalent Jira Cloud request.
 *
 * Translation is delegated to the existing CTT services. This class adds no mapping logic of its own:
 *  - JSON object bodies: APISanitisationService (URL, query params, body keys/values, JQL)
 *  - any other request:  URLSanitisationService (URL and query params, including JQL); body forwarded as is
 *
 * APIs CTT cannot translate (anything other than rest/api/2, rest/agile/1, rest/auth/1) are forwarded
 * unchanged and marked X-CTT-Translated: false. rest/api/latest and rest/agile/latest are treated as
 * rest/api/2 and rest/agile/1.0, which is what they mean on Jira DC.
 *
 * A request is rejected rather than forwarded with server IDs when it cannot be translated, or when it
 * contains a server ID that has no cloud mapping (CTT_UNMAPPED_ID, unless ctt.proxy.unmappedIds=passthrough).
 * Server and cloud IDs overlap, so a server ID sent as is can address a different entity on the cloud site.
 */
class ProxyRequestTranslator(
    private val settings: EdgeProxySettings,
    private val urlService: URLSanitisationService,
    private val apiService: APISanitisationService,
) {
    private val logger = KotlinLogging.logger(this::class.java.name)
    private val objectMapper = jacksonObjectMapper()

    fun translate(
        rawPath: String,
        rawQuery: String?,
        contentType: String?,
        body: ByteArray,
    ): ProxyRequest {
        val path = normaliseLatestVersion(rawPath)
        val pathAndQuery = path + rawQuery?.let { "?$it" }.orEmpty()

        return runCatching {
            if (SUPPORTED_API.matches(path)) {
                translateTracked(settings.serverBaseURL + pathAndQuery, contentType, body)
            } else {
                logger.debug { "API not supported for translation, forwarding unchanged: $path" }
                ProxyRequest(URI.create(settings.cloudApiURL + pathAndQuery), body, translated = false)
            }
        }.getOrElse { throw toProxyException(it) }
    }

    private fun translateTracked(
        serverURL: String,
        contentType: String?,
        body: ByteArray,
    ): ProxyRequest {
        val (request, unmapped) = UnmappedIdTracker.track { translateSupported(serverURL, contentType, body) }
        if (unmapped.isNotEmpty() && settings.unmappedIdPolicy == UnmappedIdPolicy.REJECT) {
            throw ProxyException(
                code = ProxyErrorCode.CTT_UNMAPPED_ID,
                message =
                    "CTT has no cloud ID for ${unmapped.size} server ID(s) in this request (${describe(unmapped)}). " +
                        "It was not forwarded to Jira Cloud.",
                unmappedIds = unmapped,
            )
        }
        return ProxyRequest(request.uri, request.body, translated = true, unmappedIds = unmapped)
    }

    private fun translateSupported(
        serverURL: String,
        contentType: String?,
        body: ByteArray,
    ): ProxyRequest =
        if (isJsonObject(contentType, body)) {
            val sanitised = apiService.sanitiseAPI(serverURL, body.toString(Charsets.UTF_8))
            val cloudURL = sanitised["url"] as? String ?: error("API sanitisation returned no URL")
            ProxyRequest(upstreamURI(cloudURL), objectMapper.writeValueAsBytes(sanitised["body"]), translated = true)
        } else {
            ProxyRequest(upstreamURI(urlService.sanitiseURL(serverURL)), body, translated = true)
        }

    // Sanitised URLs are built on ctt.cloudURL. Re-base them onto the configured Cloud API URL.
    private fun upstreamURI(cloudURL: String): URI {
        check(cloudURL.startsWith(settings.cloudURL)) { "Translated URL is not on ctt.cloudURL" }
        val pathAndQuery = "/" + cloudURL.removePrefix(settings.cloudURL).trimStart('/')
        return URI.create(settings.cloudApiURL + pathAndQuery)
    }

    private fun isJsonObject(
        contentType: String?,
        body: ByteArray,
    ): Boolean =
        contentType?.contains("json", ignoreCase = true) == true &&
            body.toString(Charsets.UTF_8).trimStart().startsWith("{")

    private fun toProxyException(e: Throwable): Throwable =
        when (e) {
            is ProxyException -> e
            // Raised by CTTService. Only "being (re)loaded" (503) is worth retrying. Not loaded or failed to load
            // (500) needs an operator to call /load or fix the mapping file.
            is HttpServerErrorException ->
                if (e.statusCode == HttpStatus.SERVICE_UNAVAILABLE) {
                    ProxyException(
                        code = ProxyErrorCode.CTT_MAPPINGS_NOT_READY,
                        message = e.statusText.ifEmpty { "CTT ID mappings are being loaded" },
                        cause = e,
                        retryAfterSeconds = MAPPINGS_RETRY_AFTER_SECONDS,
                    )
                } else {
                    ProxyException(
                        code = ProxyErrorCode.CTT_MAPPINGS_UNAVAILABLE,
                        message = e.statusText.ifEmpty { "CTT ID mappings are not available" },
                        cause = e,
                    )
                }
            // ClassCastException: e.g. {"jql": 123}. URISyntaxException: a URL the parser cannot read.
            is MalformedURLException, is URISyntaxException, is JsonProcessingException, is IndexOutOfBoundsException,
            is IllegalArgumentException, is IllegalStateException, is ClassCastException,
            ->
                ProxyException(
                    code = ProxyErrorCode.CTT_UNTRANSLATABLE_REQUEST,
                    message =
                        "CTT could not translate this request (${e.javaClass.simpleName}: ${e.message}). " +
                            "It was not forwarded to Jira Cloud.",
                    cause = e,
                )
            else -> e
        }

    private companion object {
        const val MAPPINGS_RETRY_AFTER_SECONDS = 30L
        const val MAX_IDS_IN_MESSAGE = 10

        fun describe(ids: Set<UnmappedId>): String =
            ids.take(MAX_IDS_IN_MESSAGE).joinToString { "${it.entityType} ${it.serverId}" } +
                if (ids.size > MAX_IDS_IN_MESSAGE) ", ..." else ""

        // Same API families and major versions JiraV2URLParser accepts.
        val SUPPORTED_API = Regex("^/rest/(api/2|agile/1|auth/1)(\\.\\d+)?(/.*)?$")
        val LATEST_API = Regex("^/rest/(api|agile)/latest(?=/|$)")

        fun normaliseLatestVersion(path: String): String =
            LATEST_API.replace(path) { if (it.groupValues[1] == "api") "/rest/api/2" else "/rest/agile/1.0" }
    }
}
