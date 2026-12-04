package com.atlassian.ctt.config

import java.net.URI

/*
 * Normalises and validates base URLs read from application.properties.
 */
object BaseURLs {
    // "your-site.atlassian.net" -> "https://your-site.atlassian.net". Trailing slashes are removed.
    // Schemes are case-insensitive (RFC 3986), so "HTTPS://..." is accepted and lower-cased.
    fun withDefaultScheme(value: String): String {
        val trimmed = value.trim().trimEnd('/')
        val schemeEnd = trimmed.indexOf("://")
        return when {
            trimmed.isEmpty() -> trimmed
            schemeEnd < 0 -> "https://$trimmed"
            else -> trimmed.substring(0, schemeEnd).lowercase() + trimmed.substring(schemeEnd)
        }
    }

    // An absolute http(s) URL with a host. Returns the value normalised by withDefaultScheme.
    fun requireAbsoluteHttpURL(
        name: String,
        value: String,
    ): String {
        val normalised = withDefaultScheme(value)
        val uri = parse(normalised)
        require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrEmpty()) {
            "$name must be an http(s) URL or a host name such as your-site.atlassian.net (got '$value')"
        }
        return normalised
    }

    // Scheme, host and optional port only. This is how CTT keys the mappings of a Jira DC.
    fun requireOrigin(
        name: String,
        value: String,
    ): String {
        val normalised = requireAbsoluteHttpURL(name, value)
        val uri = parse(normalised)
        val originOnly =
            uri != null &&
                uri.rawPath.isNullOrEmpty() &&
                listOf(uri.rawQuery, uri.rawFragment, uri.rawUserInfo).all { it == null }
        require(originOnly) {
            "$name must be scheme, host and optional port only (no path, query, fragment or user info), " +
                "e.g. https://jira.example.com (got '$value')"
        }
        return normalised
    }

    private fun parse(value: String): URI? = runCatching { URI(value) }.getOrNull()
}
