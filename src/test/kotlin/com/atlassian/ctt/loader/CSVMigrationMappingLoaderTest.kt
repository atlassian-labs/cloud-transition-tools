package com.atlassian.ctt.loader

import com.atlassian.ctt.data.loader.LoaderStatusCode
import com.atlassian.ctt.data.loader.MigrationScope
import com.atlassian.ctt.data.loader.csv.CSVMigrationMappingLoader
import com.atlassian.ctt.data.loader.csv.splitCSVLine
import com.atlassian.ctt.data.store.MigrationStore
import com.atlassian.ctt.data.store.memory.MemoryMigrationStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class CSVMigrationMappingLoaderTest {
    @TempDir
    lateinit var dir: Path

    private val serverURL = "https://jira.example.com"
    private val scope = MigrationScope("https://example.atlassian.net", serverURL)

    private fun file(content: String): Path = Files.writeString(dir.resolve("id-mappings.csv"), content)

    @Test
    fun `loads the JCMA id-mappings format`() =
        runBlocking {
            val store = MemoryMigrationStore()
            val loader =
                CSVMigrationMappingLoader(
                    scope,
                    file(
                        """
                        entityType,serverId,cloudId
                        jira:issue,17499,10542
                        jira/classic:project,10200,10300
                        jira/classic:customField,17498,10541
                        """.trimIndent(),
                    ),
                )

            val status = loader.load(store, reload = true)

            assertEquals(LoaderStatusCode.LOADED, status.code)
            assertEquals(LoaderStatusCode.LOADED, loader.getLoaderStatus().code)
            assertTrue(status.message.startsWith("Loaded 3 ID mappings"), status.message)
            assertEquals(3, store.size)
            assertEquals(10542L, store.getCloudId(serverURL, "jira:issue", 17499))
            assertEquals(10300L, store.getCloudId(serverURL, "jira/classic:project", 10200))
            assertEquals(17498L, store.getServerId(serverURL, "jira/classic:customField", 10541))
        }

    @Test
    fun `accepts report-style headers, reordered and extra columns, quotes and a byte order mark`() =
        runBlocking {
            val store = MemoryMigrationStore()
            val content =
                "﻿\"Cloud ID\",Entity Type,Server_ID,Notes\r\n" +
                    "10542,jira:issue,17499,first\r\n" +
                    "\"7f0a-uuid\",jira:workflow,\"Sales, EMEA workflow\",has a comma\r\n" +
                    "\r\n" +
                    "10300,jira/classic:project\r\n" +
                    "abc,jira:issue,17500,non-numeric cloud id\r\n"

            val status = CSVMigrationMappingLoader(scope, file(content)).load(store, reload = true)

            assertEquals(LoaderStatusCode.LOADED, status.code)
            assertEquals(1, store.size)
            assertEquals(10542L, store.getCloudId(serverURL, "jira:issue", 17499))
            assertTrue(
                status.message.endsWith(
                    "skipped 2 rows with non-numeric IDs (jira:issue: 1, jira:workflow: 1), 1 malformed rows",
                ),
                status.message,
            )
        }

    @Test
    fun `a file without the expected header fails`() =
        runBlocking {
            val loader = CSVMigrationMappingLoader(scope, file("type,from,to\njira:issue,1,2\n"))

            val status = loader.load(MemoryMigrationStore(), reload = true)

            assertEquals(LoaderStatusCode.FAILED, status.code)
            assertEquals(LoaderStatusCode.FAILED, loader.awaitCompletion().code)
        }

    @Test
    fun `an empty file fails`() =
        runBlocking {
            val status = CSVMigrationMappingLoader(scope, file("")).load(MemoryMigrationStore(), reload = true)
            assertEquals(LoaderStatusCode.FAILED, status.code)
        }

    @Test
    fun `a missing file fails`() =
        runBlocking {
            val status =
                CSVMigrationMappingLoader(scope, dir.resolve("missing.csv")).load(MemoryMigrationStore(), reload = true)
            assertEquals(LoaderStatusCode.FAILED, status.code)
            assertTrue(status.message.contains("missing.csv"), status.message)
        }

    @Test
    fun `a data store error fails the load and still completes`() =
        runBlocking {
            val store = mockk<MigrationStore> { every { store(any()) } throws IllegalStateException("db down") }
            val loader = CSVMigrationMappingLoader(scope, file("entityType,serverId,cloudId\njira:issue,1,2\n"))

            val status = loader.load(store, reload = true)

            assertEquals(LoaderStatusCode.FAILED, status.code)
            assertEquals(status, loader.awaitCompletion())
        }

    @Test
    fun `a new loader reports loading until it has run`() {
        val loader = CSVMigrationMappingLoader(scope, file("entityType,serverId,cloudId\n"))
        assertEquals(LoaderStatusCode.LOADING, loader.getLoaderStatus().code)
    }

    @Test
    fun `an interrupted load completes as failed, not loading`() =
        runBlocking {
            val store = mockk<MigrationStore> { every { store(any()) } throws AssertionError("interrupted") }
            val loader = CSVMigrationMappingLoader(scope, file("entityType,serverId,cloudId\njira:issue,1,2\n"))

            assertThrows(AssertionError::class.java) { runBlocking { loader.load(store, reload = true) } }

            assertEquals(LoaderStatusCode.FAILED, loader.awaitCompletion().code)
            assertEquals(LoaderStatusCode.FAILED, loader.getLoaderStatus().code)
        }

    @Test
    fun `reload false keeps the data store as it is`() =
        runBlocking {
            val store = MemoryMigrationStore()
            val loader = CSVMigrationMappingLoader(scope, file("entityType,serverId,cloudId\njira:issue,1,2\n"))

            val status = loader.load(store, reload = false)

            assertEquals(LoaderStatusCode.LOADED, status.code)
            assertEquals(0, store.size)
            assertNull(store.getCloudId(serverURL, "jira:issue", 1))
        }

    @Test
    fun `CSV lines are split with quotes respected`() {
        assertEquals(listOf("a", "b", "c"), splitCSVLine("a,b,c"))
        assertEquals(listOf("a", "b, c", "d"), splitCSVLine("a,\"b, c\",d"))
        assertEquals(listOf("say \"hi\"", ""), splitCSVLine("\"say \"\"hi\"\"\","))
        assertEquals(listOf(""), splitCSVLine(""))
    }
}
