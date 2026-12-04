package com.atlassian.ctt.loader

import com.atlassian.ctt.data.loader.csv.CSVMappingInitializer
import com.atlassian.ctt.data.store.memory.MemoryMigrationStore
import com.atlassian.ctt.service.CTTService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CSVMappingInitializerTest {
    @TempDir
    lateinit var dir: Path

    private val ctt = CTTService("https://example.atlassian.net", MemoryMigrationStore())

    @AfterEach
    fun tearDown() {
        ctt.destroy()
    }

    private fun initializer(
        path: String,
        serverBaseURL: String = "https://jira.example.com/",
    ) = CSVMappingInitializer(ctt, path, serverBaseURL, timeoutSeconds = 30)

    @Test
    fun `mappings from the file are available as soon as start-up completes`() {
        val file = Files.writeString(dir.resolve("map.csv"), "entityType,serverId,cloudId\njira:issue,17499,10542\n")

        initializer(file.toString()).afterSingletonsInstantiated()

        // No /rest/v1/load call: the loader is registered for the configured server and already loaded.
        val mapping = ctt.translateServerIdToCloudId("https://jira.example.com", "jira:issue", 17499)
        assertEquals(10542L, mapping.cloudId)
    }

    @Test
    fun `start-up fails when the path is not set or the file is missing`() {
        assertThrows(IllegalArgumentException::class.java) { initializer("").afterSingletonsInstantiated() }
        assertThrows(IllegalArgumentException::class.java) {
            initializer(dir.resolve("missing.csv").toString()).afterSingletonsInstantiated()
        }
    }

    @Test
    fun `start-up fails when the server base URL is invalid`() {
        val file = Files.writeString(dir.resolve("map.csv"), "entityType,serverId,cloudId\n")
        assertThrows(IllegalArgumentException::class.java) {
            initializer(file.toString(), serverBaseURL = "").afterSingletonsInstantiated()
        }
        assertThrows(IllegalArgumentException::class.java) {
            initializer(file.toString(), serverBaseURL = "https://jira.example.com/jira").afterSingletonsInstantiated()
        }
    }

    @Test
    fun `start-up fails when the file cannot be parsed`() {
        val file = Files.writeString(dir.resolve("map.csv"), "not,a,mapping\n1,2,3\n")
        assertThrows(IllegalStateException::class.java) { initializer(file.toString()).afterSingletonsInstantiated() }
    }
}
