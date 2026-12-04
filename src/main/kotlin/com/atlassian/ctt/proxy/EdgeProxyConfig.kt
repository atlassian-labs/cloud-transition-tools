package com.atlassian.ctt.proxy

import com.atlassian.ctt.service.APISanitisationService
import com.atlassian.ctt.service.CTTService
import com.atlassian.ctt.service.URLSanitisationService
import mu.KotlinLogging
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

/*
 * Wiring for the CTT edge proxy. Active only when ctt.proxy.enabled=true.
 * Requests are forwarded to ctt.cloudURL (e.g. your-site.atlassian.net) unless ctt.proxy.cloudApiURL is set.
 * Service accounts must call Jira through the API gateway:
 *   ctt.proxy.cloudApiURL=https://api.atlassian.com/ex/jira/{cloudId}
 *
 * Properties (application.properties):
 *   ctt.proxy.enabled                 true to enable the proxy (default false)
 *   ctt.proxy.serverBaseURL           base URL of the Jira DC being replaced; defaults to ctt.data.csv.serverBaseURL
 *   ctt.proxy.cloudApiURL             Jira Cloud API base URL; defaults to ctt.cloudURL
 *   ctt.proxy.unmappedIds             reject (default) or passthrough; see UnmappedIdPolicy
 *   ctt.proxy.pathPrefix              default /proxy
 *   ctt.proxy.connectTimeoutSeconds   default 10
 *   ctt.proxy.requestTimeoutSeconds   default 60
 *   ctt.proxy.maxRequestBodyBytes     default 10485760 (10 MiB)
 *   ctt.proxy.allowUnauthenticated    default false; see inboundApiKeyAuthenticator()
 *
 * Secrets: each property defaults to the environment variable in brackets, and can also reference any other
 * variable, e.g. ctt.proxy.cloud.authHeader=${MY_JIRA_AUTH}. Do not write the secret itself in the file.
 *   ctt.proxy.cloud.authHeader   (CTT_CLOUD_AUTH_HEADER)   or
 *   ctt.proxy.cloud.email        (CTT_CLOUD_EMAIL) + ctt.proxy.cloud.apiToken (CTT_CLOUD_API_TOKEN)   or
 *   ctt.proxy.cloud.bearerToken  (CTT_CLOUD_BEARER_TOKEN)
 *   ctt.proxy.apiKey             (CTT_PROXY_API_KEY)       key callers must send in X-CTT-Api-Key
 */
@Configuration
@ConditionalOnProperty(prefix = "ctt.proxy", name = ["enabled"], havingValue = "true")
class EdgeProxyConfig {
    private val logger = KotlinLogging.logger(this::class.java.name)

    // With the offline CSV loader the DC base URL is configured once, in ctt.data.csv.serverBaseURL.
    @Value("\${ctt.proxy.serverBaseURL:\${ctt.data.csv.serverBaseURL:}}")
    internal var serverBaseURL: String = ""

    @Value("\${ctt.proxy.cloudApiURL:}")
    internal var cloudApiURL: String = ""

    @Value("\${ctt.proxy.unmappedIds:reject}")
    internal var unmappedIds: String = "reject"

    @Value("\${ctt.proxy.pathPrefix:$DEFAULT_PATH_PREFIX}")
    internal var pathPrefix: String = DEFAULT_PATH_PREFIX

    @Value("\${ctt.proxy.connectTimeoutSeconds:$DEFAULT_CONNECT_TIMEOUT_SECONDS}")
    internal var connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS

    @Value("\${ctt.proxy.requestTimeoutSeconds:$DEFAULT_REQUEST_TIMEOUT_SECONDS}")
    internal var requestTimeoutSeconds: Long = DEFAULT_REQUEST_TIMEOUT_SECONDS

    @Value("\${ctt.proxy.maxRequestBodyBytes:$DEFAULT_MAX_REQUEST_BODY_BYTES}")
    internal var maxRequestBodyBytes: Int = DEFAULT_MAX_REQUEST_BODY_BYTES

    @Value("\${ctt.proxy.allowUnauthenticated:false}")
    internal var allowUnauthenticated: Boolean = false

    @Value("\${ctt.proxy.cloud.authHeader:\${${CloudCredentials.AUTH_HEADER_ENV}:}}")
    internal var cloudAuthHeader: String = ""

    @Value("\${ctt.proxy.cloud.email:\${${CloudCredentials.EMAIL_ENV}:}}")
    internal var cloudEmail: String = ""

    @Value("\${ctt.proxy.cloud.apiToken:\${${CloudCredentials.API_TOKEN_ENV}:}}")
    internal var cloudApiToken: String = ""

    @Value("\${ctt.proxy.cloud.bearerToken:\${${CloudCredentials.BEARER_TOKEN_ENV}:}}")
    internal var cloudBearerToken: String = ""

    @Value("\${ctt.proxy.apiKey:\${${InboundApiKeyAuthenticator.API_KEY_ENV}:}}")
    internal var proxyApiKey: String = ""

    @Bean
    fun edgeProxySettings(ctt: CTTService): EdgeProxySettings =
        EdgeProxySettings(
            serverBaseURL = serverBaseURL,
            cloudURL = ctt.cloudURL,
            cloudApiURL = cloudApiURL,
            pathPrefix = pathPrefix,
            limits =
                EdgeProxyLimits(
                    connectTimeout = Duration.ofSeconds(connectTimeoutSeconds),
                    requestTimeout = Duration.ofSeconds(requestTimeoutSeconds),
                    maxRequestBodyBytes = maxRequestBodyBytes,
                ),
            unmappedIdPolicy = UnmappedIdPolicy.parse(unmappedIds),
        ).also { logger.info { "CTT edge proxy enabled: $it" } }

    @Bean
    fun cloudCredentials(): CloudCredentials =
        CloudCredentials.of(cloudAuthHeader, cloudEmail, cloudApiToken, cloudBearerToken).also {
            logger.info { "CTT edge proxy calls Jira Cloud with ${it.scheme} credentials from the environment" }
        }

    /*
     * The proxy acts in Jira Cloud as the account whose credentials are in the environment.
     * Without an inbound key, anyone who can reach CTT could do the same, so running without one
     * must be an explicit choice (ctt.proxy.allowUnauthenticated=true) for trusted networks only.
     */
    @Bean
    fun inboundApiKeyAuthenticator(): InboundApiKeyAuthenticator {
        val authenticator = InboundApiKeyAuthenticator(proxyApiKey)
        check(authenticator.enabled || allowUnauthenticated) {
            "The CTT edge proxy forwards requests with the Jira Cloud credentials from the environment. " +
                "Set ctt.proxy.apiKey (${InboundApiKeyAuthenticator.API_KEY_ENV}) so that callers must send the " +
                "${InboundApiKeyAuthenticator.HEADER} header, or set ctt.proxy.allowUnauthenticated=true " +
                "if CTT is reachable only from a trusted network."
        }
        if (!authenticator.enabled) {
            logger.warn { "CTT edge proxy accepts unauthenticated requests (ctt.proxy.allowUnauthenticated=true)" }
        }
        return authenticator
    }

    @Bean
    fun cloudForwarder(settings: EdgeProxySettings): CloudForwarder =
        CloudForwarder(CloudForwarder.httpClient(settings.connectTimeout), settings.requestTimeout)

    @Bean
    fun proxyRequestTranslator(
        settings: EdgeProxySettings,
        urlService: URLSanitisationService,
        apiService: APISanitisationService,
    ): ProxyRequestTranslator = ProxyRequestTranslator(settings, urlService, apiService)

    companion object {
        const val DEFAULT_PATH_PREFIX = "/proxy"
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 10L
        const val DEFAULT_REQUEST_TIMEOUT_SECONDS = 60L
        const val DEFAULT_MAX_REQUEST_BODY_BYTES = 10 * 1024 * 1024
    }
}
