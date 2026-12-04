package com.atlassian.ctt.proxy

import java.util.Base64

/*
 * Credentials the edge proxy uses to call Jira Cloud. Configure exactly one of:
 *
 *   ctt.proxy.cloud.authHeader   (env CTT_CLOUD_AUTH_HEADER)   full header value: "Basic <base64>" or "Bearer <token>"
 *   ctt.proxy.cloud.email +      (env CTT_CLOUD_EMAIL)         account email and API token, sent as Basic auth
 *   ctt.proxy.cloud.apiToken     (env CTT_CLOUD_API_TOKEN)
 *   ctt.proxy.cloud.bearerToken  (env CTT_CLOUD_BEARER_TOKEN)  service-account scoped token or OAuth access token
 *
 * Keep the secret itself in an environment variable and reference it from application.properties,
 * e.g. ctt.proxy.cloud.authHeader=${CTT_CLOUD_AUTH_HEADER}. Credentials are never logged.
 * The caller's own Authorization header (a DC PAT or DC basic auth) is never forwarded to Jira Cloud.
 */
class CloudCredentials private constructor(
    private val authorization: String,
    val scheme: Scheme,
) {
    enum class Scheme(
        val prefix: String,
    ) {
        BASIC("Basic "),
        BEARER("Bearer "),
    }

    fun authorizationHeader(): String = authorization

    override fun toString(): String = "CloudCredentials(scheme=$scheme)"

    companion object {
        const val AUTH_HEADER_ENV = "CTT_CLOUD_AUTH_HEADER"
        const val EMAIL_ENV = "CTT_CLOUD_EMAIL"
        const val API_TOKEN_ENV = "CTT_CLOUD_API_TOKEN"
        const val BEARER_TOKEN_ENV = "CTT_CLOUD_BEARER_TOKEN"

        private const val OPTIONS =
            "ctt.proxy.cloud.authHeader ($AUTH_HEADER_ENV), ctt.proxy.cloud.email + ctt.proxy.cloud.apiToken " +
                "($EMAIL_ENV + $API_TOKEN_ENV), or ctt.proxy.cloud.bearerToken ($BEARER_TOKEN_ENV)"

        fun of(
            authHeader: String?,
            email: String?,
            apiToken: String?,
            bearerToken: String?,
        ): CloudCredentials {
            val header = authHeader?.trim().orEmpty()
            val user = email?.trim().orEmpty()
            val token = apiToken?.trim().orEmpty()
            val bearer = bearerToken?.trim().orEmpty()

            val configured = listOf(header.isNotEmpty(), user.isNotEmpty() || token.isNotEmpty(), bearer.isNotEmpty())
            require(configured.count { it } <= 1) { "Configure only one way to authenticate to Jira Cloud: $OPTIONS" }
            require(configured.any { it }) { "The edge proxy needs Jira Cloud credentials: set $OPTIONS" }

            return when {
                header.isNotEmpty() -> fromHeader(header)
                bearer.isNotEmpty() -> fromBearerToken(bearer)
                else -> basic(user, token)
            }
        }

        private fun fromHeader(header: String): CloudCredentials {
            val scheme = Scheme.entries.firstOrNull { header.startsWith(it.prefix, ignoreCase = true) }
            require(scheme != null && isWellFormedToken(header.substring(scheme.prefix.length).trimStart())) {
                "ctt.proxy.cloud.authHeader ($AUTH_HEADER_ENV) must be a full Authorization header value: " +
                    "'Basic <base64 of email:api-token>' or 'Bearer <token>', " +
                    "with no spaces or line breaks in the token"
            }
            return CloudCredentials(header, scheme)
        }

        private fun fromBearerToken(token: String): CloudCredentials {
            require(isWellFormedToken(token)) {
                "ctt.proxy.cloud.bearerToken ($BEARER_TOKEN_ENV) must be a single token with no spaces or line breaks"
            }
            return CloudCredentials(Scheme.BEARER.prefix + token, Scheme.BEARER)
        }

        // Whitespace or a control character (e.g. a line break pasted with the token) makes the header invalid.
        // Rejecting it here fails at start-up instead of on the first proxied request.
        private fun isWellFormedToken(token: String): Boolean =
            token.isNotEmpty() && token.none { it.isWhitespace() || it.isISOControl() }

        private fun basic(
            user: String,
            token: String,
        ): CloudCredentials {
            require(user.isNotEmpty() && token.isNotEmpty()) {
                "Set both ctt.proxy.cloud.email ($EMAIL_ENV) and ctt.proxy.cloud.apiToken ($API_TOKEN_ENV)"
            }
            val encoded = Base64.getEncoder().encodeToString("$user:$token".toByteArray(Charsets.UTF_8))
            return CloudCredentials(Scheme.BASIC.prefix + encoded, Scheme.BASIC)
        }
    }
}
