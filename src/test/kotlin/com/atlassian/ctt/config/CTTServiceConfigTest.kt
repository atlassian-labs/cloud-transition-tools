package com.atlassian.ctt.config

import com.atlassian.ctt.data.loader.csv.CSVMigrationMappingLoader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Path

class CTTServiceConfigTest {
    private val site = "https://your-site.atlassian.net"

    @Test
    fun `base URLs get https when no scheme is given`() {
        assertEquals(site, BaseURLs.withDefaultScheme("your-site.atlassian.net"))
        assertEquals(site, BaseURLs.withDefaultScheme(" https://your-site.atlassian.net/ "))
        assertEquals("http://localhost:8080", BaseURLs.withDefaultScheme("http://localhost:8080"))
        assertEquals("", BaseURLs.withDefaultScheme("  "))
    }

    @Test
    fun `base URLs are validated`() {
        assertEquals("https://jira.example.com", BaseURLs.requireOrigin("x", "jira.example.com/"))
        assertEquals(
            "https://api.atlassian.com/ex/jira/1",
            BaseURLs.requireAbsoluteHttpURL("x", "api.atlassian.com/ex/jira/1"),
        )
        assertThrows(IllegalArgumentException::class.java) { BaseURLs.requireAbsoluteHttpURL("x", "") }
        assertThrows(IllegalArgumentException::class.java) { BaseURLs.requireAbsoluteHttpURL("x", "ftp://host") }
        assertThrows(IllegalArgumentException::class.java) { BaseURLs.requireAbsoluteHttpURL("x", "<CLOUD_URL>") }
        assertThrows(IllegalArgumentException::class.java) {
            BaseURLs.requireOrigin("x", "https://jira.example.com/jira")
        }
    }

    @Test
    fun `URL schemes are case-insensitive`() {
        assertEquals("https://jira.example.com", BaseURLs.withDefaultScheme("HTTPS://jira.example.com"))
        assertEquals("http://jira.example.com", BaseURLs.requireAbsoluteHttpURL("x", "Http://jira.example.com/"))
        assertEquals("https://jira.example.com", BaseURLs.requireOrigin("x", "Https://jira.example.com"))
    }

    @Test
    fun `an origin has no query, fragment or user info`() {
        assertEquals("https://jira.example.com:8443", BaseURLs.requireOrigin("x", "https://jira.example.com:8443"))
        val notOrigins =
            listOf(
                "https://jira.example.com?x=1",
                "https://jira.example.com#frag",
                "https://user@jira.example.com",
            )
        for (bad in notOrigins) {
            assertThrows(IllegalArgumentException::class.java, { BaseURLs.requireOrigin("x", bad) }, bad)
        }
    }

    @Test
    fun `cloudURL accepts a bare host name`() {
        val config = CTTServiceConfig().apply { cloudURL = "your-site.atlassian.net" }
        assertEquals("https://your-site.atlassian.net", config.cloudURL())
    }

    @Test
    fun `csv loader type creates the offline loader for the requested server`() {
        val config =
            CTTServiceConfig().apply {
                cloudURL = "your-site.atlassian.net"
                dataLoaderType = "csv"
                csvPath = "/data/id-mappings.csv"
            }

        val loader = config.migrationMappingLoader("https://jira.example.com", "unused")

        assertTrue(loader is CSVMigrationMappingLoader)
        assertEquals(Path.of("/data/id-mappings.csv"), (loader as CSVMigrationMappingLoader).path)
        assertEquals("https://your-site.atlassian.net", loader.scope.cloudSiteURL)
        assertEquals("https://jira.example.com", loader.scope.serverBaseURL)
    }

    @Test
    fun `jcma loader type requires the caller's DC credentials`() {
        val config =
            CTTServiceConfig().apply {
                cloudURL = "your-site.atlassian.net"
                dataLoaderType = "jcma"
            }
        assertThrows(MissingDcCredentialsException::class.java) {
            config.migrationMappingLoader("https://jira.example.com", " ")
        }
    }

    @Test
    fun `csv loader type requires a path`() {
        val config =
            CTTServiceConfig().apply {
                cloudURL = "your-site.atlassian.net"
                dataLoaderType = "csv"
            }
        assertThrows(IllegalArgumentException::class.java) {
            config.migrationMappingLoader("https://jira.example.com", "")
        }
    }
}
