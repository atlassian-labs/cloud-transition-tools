package com.atlassian.ctt.proxy

import com.atlassian.ctt.service.UnmappedId
import org.springframework.http.HttpStatus

/*
 * Errors the edge proxy answers itself (the request is not forwarded to Jira Cloud).
 * The code is returned in the X-CTT-Error header and in the body under ctt.errorCode.
 */
enum class ProxyErrorCode(
    val status: HttpStatus,
) {
    CTT_UNAUTHORIZED(HttpStatus.UNAUTHORIZED),
    CTT_BODY_TOO_LARGE(HttpStatus.CONTENT_TOO_LARGE),
    CTT_UNTRANSLATABLE_REQUEST(HttpStatus.UNPROCESSABLE_CONTENT),
    CTT_UNMAPPED_ID(HttpStatus.UNPROCESSABLE_CONTENT),
    CTT_MAPPINGS_NOT_READY(HttpStatus.SERVICE_UNAVAILABLE),
    CTT_MAPPINGS_UNAVAILABLE(HttpStatus.INTERNAL_SERVER_ERROR),
    CTT_CLOUD_UNREACHABLE(HttpStatus.BAD_GATEWAY),
    CTT_CLOUD_TIMEOUT(HttpStatus.GATEWAY_TIMEOUT),
}

/*
 * Raised when the edge proxy answers a request itself instead of forwarding it to Jira Cloud.
 * The controller turns it into a Jira-style error body:
 *   {"errorMessages": [...], "errors": {}, "ctt": {"errorCode": "...", "unmappedIds": [...]}}
 */
class ProxyException(
    val code: ProxyErrorCode,
    override val message: String,
    cause: Throwable? = null,
    val retryAfterSeconds: Long? = null,
    val unmappedIds: Set<UnmappedId> = emptySet(),
) : RuntimeException(message, cause) {
    val status: Int
        get() = code.status.value()

    private companion object {
        private const val serialVersionUID = 1L
    }
}
