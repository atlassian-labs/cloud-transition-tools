package com.atlassian.ctt.proxy

import com.atlassian.ctt.data.loader.MigrationScope
import com.atlassian.ctt.data.loader.csv.CSVMigrationMappingLoader
import com.atlassian.ctt.data.store.memory.MemoryMigrationStore
import com.atlassian.ctt.integrations.api.JiraV2ApiParser
import com.atlassian.ctt.integrations.jql.JQLSanitisationLibrary
import com.atlassian.ctt.integrations.url.JiraV2URLParser
import com.atlassian.ctt.service.APISanitisationService
import com.atlassian.ctt.service.CTTService
import com.atlassian.ctt.service.JQLSanitisationService
import com.atlassian.ctt.service.URLSanitisationService
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.client.HttpServerErrorException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import java.util.concurrent.TimeUnit

class EdgeProxyControllerTest {
    @TempDir
    lateinit var dir: Path

    private val serverURL = "https://jira.example.com"
    private val cloudURL = "https://example.atlassian.net"
    private val email = "svc-ctt@example.com"
    private val apiToken = "cloud-api-token"
    private val expectedCloudAuth =
        "Basic " + Base64.getEncoder().encodeToString("$email:$apiToken".toByteArray())

    // Real lookup service, loaded the way the offline loader loads it at start-up.
    private lateinit var ctt: CTTService
    private lateinit var upstream: MockWebServer
    private lateinit var mockMvc: MockMvc

    @BeforeEach
    fun setUp() {
        ctt = CTTService(cloudURL, MemoryMigrationStore())
        val file =
            Files.writeString(
                dir.resolve("id-mappings.csv"),
                "entityType,serverId,cloudId\njira:issue,17499,10542\njira/classic:project,10200,10300\n",
            )
        val loader = CSVMigrationMappingLoader(MigrationScope(cloudURL, serverURL), file)
        ctt.load(loader, reload = true)
        runBlocking { loader.awaitCompletion() }

        upstream = MockWebServer().apply { start() }
        mockMvc = proxy()
    }

    @AfterEach
    fun tearDown() {
        upstream.shutdown()
        ctt.destroy()
    }

    private fun proxy(
        apiKey: String? = null,
        maxRequestBodyBytes: Int = 1024 * 1024,
        cloudApiURL: String = upstream.url("/").toString(),
        unmappedIdPolicy: UnmappedIdPolicy = UnmappedIdPolicy.REJECT,
        lookup: CTTService = ctt,
    ): MockMvc {
        val settings =
            EdgeProxySettings(
                serverBaseURL = serverURL,
                cloudURL = cloudURL,
                cloudApiURL = cloudApiURL,
                pathPrefix = "/proxy",
                limits = EdgeProxyLimits(Duration.ofSeconds(2), Duration.ofSeconds(5), maxRequestBodyBytes),
                unmappedIdPolicy = unmappedIdPolicy,
            )
        val jqlService = JQLSanitisationService(lookup, JQLSanitisationLibrary())
        val urlService = URLSanitisationService(lookup, jqlService, JiraV2URLParser())
        val apiService = APISanitisationService(lookup, urlService, jqlService, JiraV2ApiParser())
        val controller =
            EdgeProxyController(
                settings,
                InboundApiKeyAuthenticator(apiKey),
                CloudCredentials.of(null, email, apiToken, null),
                ProxyRequestTranslator(settings, urlService, apiService),
                CloudForwarder(CloudForwarder.httpClient(settings.connectTimeout), settings.requestTimeout),
            )
        return MockMvcBuilders
            .standaloneSetup(controller)
            .addPlaceholderValue("ctt.proxy.pathPrefix", "/proxy")
            .build()
    }

    private fun enqueueOk(body: String = """{"ok":true}""") {
        upstream.enqueue(
            MockResponse()
                .setResponseCode(HttpStatus.OK.value())
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
    }

    private fun takeUpstreamRequest(): RecordedRequest {
        val recorded = upstream.takeRequest(5, TimeUnit.SECONDS)
        assertNotNull(recorded, "Expected a request to reach the upstream")
        return recorded!!
    }

    private fun json(text: String) = jacksonObjectMapper().readTree(text)

    @Test
    fun `GET is forwarded with translated path, cloud credentials and no DC credentials`() {
        enqueueOk("""{"id":"10542","key":"PRJ-1"}""")

        mockMvc
            .perform(
                get("/proxy/rest/api/2/issue/17499?fields=summary")
                    .header("Authorization", "Bearer dc-personal-access-token")
                    .header("Cookie", "JSESSIONID=dc-session")
                    .header("X-Forwarded-For", "10.1.2.3")
                    .header("Accept", "application/json"),
            ).andExpect(status().isOk)
            .andExpect(header().string(ProxyHeaders.TRANSLATED, "true"))
            .andExpect(header().doesNotExist(ProxyHeaders.UNMAPPED))
            .andExpect(header().doesNotExist(ProxyHeaders.UNMAPPED_COUNT))
            .andExpect(content().json("""{"id":"10542","key":"PRJ-1"}"""))

        val recorded = takeUpstreamRequest()
        assertEquals("GET", recorded.method)
        assertEquals("/rest/api/2/issue/10542?fields=summary", recorded.path)
        assertEquals(expectedCloudAuth, recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("Cookie"))
        assertNull(recorded.getHeader("X-Forwarded-For"))
        assertEquals("application/json", recorded.getHeader("Accept"))
    }

    @Test
    fun `JSON body is translated, including JQL, before forwarding`() {
        enqueueOk()

        mockMvc
            .perform(
                post("/proxy/rest/api/2/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"jql":"project = 10200 AND issue = 17499","maxResults":10,"fields":["summary"]}"""),
            ).andExpect(status().isOk)
            .andExpect(header().string(ProxyHeaders.TRANSLATED, "true"))

        val recorded = takeUpstreamRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/rest/api/2/search", recorded.path)
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals(
            json("""{"jql":"project = 10300 AND issue = 10542","maxResults":10,"fields":["summary"]}"""),
            json(recorded.body.readUtf8()),
        )
    }

    @Test
    fun `numeric IDs in a JSON body and path are translated for the agile API`() {
        enqueueOk()

        mockMvc
            .perform(
                put("/proxy/rest/agile/1.0/issue/17499/estimation?boardId=55")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"issueId":17499,"value":"5"}"""),
            ).andExpect(status().isOk)

        val recorded = takeUpstreamRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("/rest/agile/1.0/issue/10542/estimation?boardId=55", recorded.path)
        assertEquals(json("""{"issueId":10542,"value":"5"}"""), json(recorded.body.readUtf8()))
    }

    @Test
    fun `transition requests keep the transition ID and translate the issue ID`() {
        enqueueOk()

        mockMvc
            .perform(
                post("/proxy/rest/api/2/issue/17499/transitions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"transition":{"id":"31"},"update":{"labels":[{"add":"triaged"}]}}"""),
            ).andExpect(status().isOk)

        val recorded = takeUpstreamRequest()
        assertEquals("/rest/api/2/issue/10542/transitions", recorded.path)
        assertEquals(
            json("""{"transition":{"id":"31"},"update":{"labels":[{"add":"triaged"}]}}"""),
            json(recorded.body.readUtf8()),
        )
    }

    @Test
    fun `non-JSON body is forwarded unchanged while the URL is translated`() {
        enqueueOk()

        mockMvc
            .perform(
                post("/proxy/rest/api/2/issue/17499/attachments")
                    .contentType(MediaType.TEXT_PLAIN)
                    .header("X-Atlassian-Token", "no-check")
                    .content("raw-bytes"),
            ).andExpect(status().isOk)

        val recorded = takeUpstreamRequest()
        assertEquals("/rest/api/2/issue/10542/attachments", recorded.path)
        assertEquals("raw-bytes", recorded.body.readUtf8())
        assertEquals("no-check", recorded.getHeader("X-Atlassian-Token"))
    }

    @Test
    fun `rest api latest is treated as rest api 2`() {
        enqueueOk()

        mockMvc.perform(get("/proxy/rest/api/latest/issue/17499")).andExpect(status().isOk)

        assertEquals("/rest/api/2/issue/10542", takeUpstreamRequest().path)
    }

    @Test
    fun `APIs CTT cannot translate are forwarded unchanged and flagged`() {
        enqueueOk()

        mockMvc
            .perform(get("/proxy/rest/greenhopper/1.0/rapidview/17499"))
            .andExpect(status().isOk)
            .andExpect(header().string(ProxyHeaders.TRANSLATED, "false"))

        assertEquals("/rest/greenhopper/1.0/rapidview/17499", takeUpstreamRequest().path)
    }

    @Test
    fun `a server ID without a mapping is rejected with CTT_UNMAPPED_ID`() {
        mockMvc
            .perform(get("/proxy/rest/api/2/issue/99999"))
            .andExpect(status().isUnprocessableContent)
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_UNMAPPED_ID"))
            .andExpect(jsonPath("$.ctt.errorCode").value("CTT_UNMAPPED_ID"))
            .andExpect(jsonPath("$.ctt.unmappedIds[0].entityType").value("jira:issue"))
            .andExpect(jsonPath("$.ctt.unmappedIds[0].serverId").value(99999))
            .andExpect(jsonPath("$.errorMessages[0]").value(containsString("jira:issue 99999")))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `all unmapped IDs in a request are reported together, including JQL`() {
        mockMvc
            .perform(
                post("/proxy/rest/api/2/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"jql":"project = 77777 AND issue in (17499, 88888)"}"""),
            ).andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("$.ctt.unmappedIds.length()").value(2))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `with the passthrough policy unmapped IDs are forwarded and flagged`() {
        enqueueOk()

        proxy(unmappedIdPolicy = UnmappedIdPolicy.PASSTHROUGH)
            .perform(get("/proxy/rest/api/2/issue/99999"))
            .andExpect(status().isOk)
            .andExpect(header().string(ProxyHeaders.UNMAPPED, "jira:issue/99999"))
            .andExpect(header().string(ProxyHeaders.UNMAPPED_COUNT, "1"))

        assertEquals("/rest/api/2/issue/99999", takeUpstreamRequest().path)
    }

    @Test
    fun `a long list of unmapped IDs is marked as truncated and counted`() {
        enqueueOk()
        val serverIds = (1..25).map { 90000 + it }
        val jql = serverIds.joinToString(" OR ") { "issue = $it" }

        proxy(unmappedIdPolicy = UnmappedIdPolicy.PASSTHROUGH)
            .perform(
                post("/proxy/rest/api/2/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"jql":"$jql"}"""),
            ).andExpect(status().isOk)
            .andExpect(header().string(ProxyHeaders.UNMAPPED_COUNT, "25"))
            .andExpect { result ->
                // The JQL parser reports IDs in its own order, so only the shape is checked.
                val listed =
                    result.response
                        .getHeader(ProxyHeaders.UNMAPPED)
                        .orEmpty()
                        .split(", ")
                assertEquals(21, listed.size)
                assertEquals("...", listed.last())
                assertTrue(serverIds.map { "jira:issue/$it" }.containsAll(listed.dropLast(1)))
            }
    }

    @Test
    fun `upstream status, headers and body are passed back unchanged`() {
        upstream.enqueue(
            MockResponse()
                .setResponseCode(HttpStatus.TOO_MANY_REQUESTS.value())
                .setHeader("Retry-After", "7")
                .setHeader("Content-Type", "application/json")
                .setBody("""{"errorMessages":["Rate limit exceeded"]}"""),
        )

        mockMvc
            .perform(get("/proxy/rest/api/2/issue/17499"))
            .andExpect(status().isTooManyRequests)
            .andExpect(header().string("Retry-After", "7"))
            .andExpect(content().json("""{"errorMessages":["Rate limit exceeded"]}"""))
    }

    @Test
    fun `request is not forwarded while mappings are loading`() {
        val loading = "Data Mapping is being Loaded. Please try after some time"
        val loadingLookup =
            mockk<CTTService> {
                every { cloudURL } returns this@EdgeProxyControllerTest.cloudURL
                every { translateServerIdToCloudId(any(), any(), any()) } throws
                    HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE, loading)
            }

        proxy(lookup = loadingLookup)
            .perform(get("/proxy/rest/api/2/issue/17499"))
            .andExpect(status().isServiceUnavailable)
            .andExpect(header().string(ProxyHeaders.RETRY_AFTER, "30"))
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_MAPPINGS_NOT_READY"))
            .andExpect(jsonPath("$.errorMessages[0]").value(loading))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `request is not forwarded when mappings are not loaded, and is not worth retrying`() {
        val notLoaded = "Data Mapping not loaded for $serverURL. Please load the data mapping"
        val notLoadedLookup =
            mockk<CTTService> {
                every { cloudURL } returns this@EdgeProxyControllerTest.cloudURL
                every { translateServerIdToCloudId(any(), any(), any()) } throws
                    HttpServerErrorException(HttpStatus.INTERNAL_SERVER_ERROR, notLoaded)
            }

        proxy(lookup = notLoadedLookup)
            .perform(get("/proxy/rest/api/2/issue/17499"))
            .andExpect(status().isInternalServerError)
            .andExpect(header().doesNotExist(ProxyHeaders.RETRY_AFTER))
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_MAPPINGS_UNAVAILABLE"))
            .andExpect(jsonPath("$.errorMessages[0]").value(notLoaded))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `JQL that is not a string is rejected, not forwarded`() {
        mockMvc
            .perform(
                post("/proxy/rest/api/2/search")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"jql":123}"""),
            ).andExpect(status().isUnprocessableContent)
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_UNTRANSLATABLE_REQUEST"))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `request that cannot be translated is rejected, not forwarded with server IDs`() {
        // Existing URL parser limitation: a query parameter without '=' cannot be parsed.
        mockMvc
            .perform(get("/proxy/rest/api/2/issue/17499?expand"))
            .andExpect(status().isUnprocessableContent)
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_UNTRANSLATABLE_REQUEST"))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `API key is required when configured and never forwarded`() {
        val secured = proxy(apiKey = "proxy-key")
        enqueueOk()

        secured
            .perform(get("/proxy/rest/api/2/issue/17499"))
            .andExpect(status().isUnauthorized)
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_UNAUTHORIZED"))
        secured
            .perform(get("/proxy/rest/api/2/issue/17499").header(InboundApiKeyAuthenticator.HEADER, "wrong"))
            .andExpect(status().isUnauthorized)
        assertEquals(0, upstream.requestCount)

        secured
            .perform(get("/proxy/rest/api/2/issue/17499").header(InboundApiKeyAuthenticator.HEADER, "proxy-key"))
            .andExpect(status().isOk)
        assertNull(takeUpstreamRequest().getHeader(InboundApiKeyAuthenticator.HEADER))
    }

    @Test
    fun `oversized body is rejected`() {
        proxy(maxRequestBodyBytes = 8)
            .perform(
                post("/proxy/rest/api/2/issue")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"fields":{"summary":"longer than eight bytes"}}"""),
            ).andExpect(status().isContentTooLarge)
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_BODY_TOO_LARGE"))

        assertEquals(0, upstream.requestCount)
    }

    @Test
    fun `unreachable Jira Cloud gives 502`() {
        val closed = MockWebServer().apply { start() }
        val closedURL = closed.url("/").toString()
        closed.shutdown()

        proxy(cloudApiURL = closedURL)
            .perform(get("/proxy/rest/api/2/issue/17499"))
            .andExpect(status().isBadGateway)
            .andExpect(header().string(ProxyHeaders.ERROR, "CTT_CLOUD_UNREACHABLE"))
    }
}
