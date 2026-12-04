package com.atlassian.ctt.proxy

import java.security.MessageDigest

/*
 * Optional authentication of callers of the edge proxy.
 * When CTT_PROXY_API_KEY is set, every proxied request must carry it in the X-CTT-Api-Key header.
 * The header is checked in constant time and is never forwarded to Jira Cloud.
 */
class InboundApiKeyAuthenticator(
    apiKey: String?,
) {
    private val expected: ByteArray? = apiKey?.trim()?.takeIf { it.isNotEmpty() }?.toByteArray(Charsets.UTF_8)

    val enabled: Boolean
        get() = expected != null

    fun isAuthorised(presentedKey: String?): Boolean =
        when {
            expected == null -> true
            presentedKey == null -> false
            else -> MessageDigest.isEqual(expected, presentedKey.toByteArray(Charsets.UTF_8))
        }

    override fun toString(): String = "InboundApiKeyAuthenticator(enabled=$enabled)"

    companion object {
        const val API_KEY_ENV = "CTT_PROXY_API_KEY"
        const val HEADER = "X-CTT-Api-Key"
    }
}
