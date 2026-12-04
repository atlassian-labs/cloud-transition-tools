package com.atlassian.ctt.service

import com.atlassian.ctt.data.loader.MigrationScope
import com.atlassian.ctt.data.loader.csv.CSVMigrationMappingLoader
import com.atlassian.ctt.data.store.memory.MemoryMigrationStore
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class UnmappedIdTrackerTest {
    @TempDir
    lateinit var dir: Path

    private val serverURL = "https://jira.example.com"
    private val ctt = CTTService("https://example.atlassian.net", MemoryMigrationStore())

    @AfterEach
    fun tearDown() {
        ctt.destroy()
    }

    private fun load() {
        val file = Files.writeString(dir.resolve("map.csv"), "entityType,serverId,cloudId\njira:issue,17499,10542\n")
        val loader = CSVMigrationMappingLoader(MigrationScope("https://example.atlassian.net", serverURL), file)
        ctt.load(loader, reload = true)
        runBlocking { loader.awaitCompletion() }
    }

    @Test
    fun `lookup misses are recorded while tracking and the lookup result is unchanged`() {
        load()

        val (cloudIds, misses) =
            UnmappedIdTracker.track {
                listOf(17499L, 99999L, 99999L).map {
                    ctt.translateServerIdToCloudId(serverURL, "jira:issue", it).cloudId
                }
            }

        assertEquals(listOf(10542L, 0L, 0L), cloudIds)
        assertEquals(setOf(UnmappedId("jira:issue", 99999)), misses)
    }

    @Test
    fun `misses in a nested scope also count for the enclosing scope`() {
        val (inner, outer) =
            UnmappedIdTracker.track {
                UnmappedIdTracker.record("jira:issue", 1)
                val (_, nested) = UnmappedIdTracker.track { UnmappedIdTracker.record("jira:issue", 2) }
                nested
            }

        assertEquals(setOf(UnmappedId("jira:issue", 2)), inner)
        assertEquals(setOf(UnmappedId("jira:issue", 1), UnmappedId("jira:issue", 2)), outer)
    }

    @Test
    fun `nothing is recorded outside tracking`() {
        load()
        ctt.translateServerIdToCloudId(serverURL, "jira:issue", 99999)

        val (_, misses) = UnmappedIdTracker.track { }

        assertEquals(emptySet<UnmappedId>(), misses)
    }
}
