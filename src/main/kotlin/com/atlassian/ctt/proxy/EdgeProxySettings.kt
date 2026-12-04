package com.atlassian.ctt.proxy

import com.atlassian.ctt.config.BaseURLs
import java.time.Duration

/*
 * Settings for the CTT edge proxy: a reverse proxy that accepts requests written for Jira Data Center,
 * translates server IDs to cloud IDs and forwards them to Jira Cloud.
 *
 * serverBaseURL   Base URL of the Jira DC the proxy stands in for, e.g. https://jira.example.com.
 *                 Must be the scope the mappings were loaded for (ctt.data.csv.serverBaseURL, or
 *                 serverBaseURL of /rest/v1/load). Scheme, host and optional port only.
 * cloudURL        ctt.cloudURL. URL sanitisation produces URLs on this base.
 * cloudApiURL     ctt.proxy.cloudApiURL: where requests are sent. Defaults to cloudURL, e.g.
 *                 https://your-site.atlassian.net. Service accounts must call Jira through the API gateway
 *                 instead: https://api.atlassian.com/ex/jira/{cloudId}. Host names without a scheme get https://.
 * pathPrefix      Prefix under the servlet context, e.g. /proxy -> /ctt/proxy/rest/api/2/...
 *                 An empty prefix serves the DC paths unchanged (/ctt/rest/api/2/...).
 * unmappedIdPolicy What to do with a server ID that has no cloud mapping (default: reject the request).
 */
class EdgeProxySettings(
    serverBaseURL: String,
    val cloudURL: String,
    cloudApiURL: String,
    pathPrefix: String,
    val limits: EdgeProxyLimits,
    val unmappedIdPolicy: UnmappedIdPolicy = UnmappedIdPolicy.REJECT,
) {
    val connectTimeout: Duration get() = limits.connectTimeout
    val requestTimeout: Duration get() = limits.requestTimeout
    val maxRequestBodyBytes: Int get() = limits.maxRequestBodyBytes

    val serverBaseURL: String = BaseURLs.requireOrigin("ctt.proxy.serverBaseURL", serverBaseURL)
    val cloudApiURL: String =
        BaseURLs.requireAbsoluteHttpURL(
            "ctt.proxy.cloudApiURL (or ctt.cloudURL)",
            cloudApiURL.ifBlank { cloudURL },
        )
    val pathPrefix: String =
        pathPrefix.trim().trimEnd('/').also {
            require(it.isEmpty() || it.startsWith("/")) { "ctt.proxy.pathPrefix must be empty or start with '/'" }
        }

    override fun toString(): String =
        "EdgeProxySettings(serverBaseURL=$serverBaseURL, cloudApiURL=$cloudApiURL, pathPrefix='$pathPrefix', " +
            "unmappedIds=$unmappedIdPolicy, $limits)"
}

// What the proxy does with a server ID that has no cloud mapping (ctt.proxy.unmappedIds).
enum class UnmappedIdPolicy {
    // Answer 422 CTT_UNMAPPED_ID and do not forward the request.
    REJECT,

    // Forward the server ID unchanged and list it in the X-CTT-Unmapped response header.
    PASSTHROUGH,
    ;

    companion object {
        fun parse(value: String): UnmappedIdPolicy =
            requireNotNull(entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }) {
                "ctt.proxy.unmappedIds must be 'reject' or 'passthrough' (got '$value')"
            }
    }
}

// Timeouts and size limit for proxied requests.
data class EdgeProxyLimits(
    val connectTimeout: Duration,
    val requestTimeout: Duration,
    val maxRequestBodyBytes: Int,
) {
    init {
        require(maxRequestBodyBytes in 1 until Int.MAX_VALUE) { "ctt.proxy.maxRequestBodyBytes must be positive" }
        require(!connectTimeout.isNegative && !connectTimeout.isZero) { "ctt.proxy.connectTimeoutSeconds must be > 0" }
        require(!requestTimeout.isNegative && !requestTimeout.isZero) { "ctt.proxy.requestTimeoutSeconds must be > 0" }
    }
}
