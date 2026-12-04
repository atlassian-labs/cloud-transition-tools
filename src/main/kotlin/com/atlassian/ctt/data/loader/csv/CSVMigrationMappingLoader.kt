package com.atlassian.ctt.data.loader.csv

import com.atlassian.ctt.data.loader.LoaderStatus
import com.atlassian.ctt.data.loader.LoaderStatusCode
import com.atlassian.ctt.data.loader.MigrationMappingLoader
import com.atlassian.ctt.data.loader.MigrationScope
import com.atlassian.ctt.data.store.MigrationMapping
import com.atlassian.ctt.data.store.MigrationStore
import kotlinx.coroutines.CompletableDeferred
import mu.KotlinLogging
import java.io.BufferedReader
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/*
 * Offline loader: reads ID mappings from a CSV file on disk instead of calling JCMA on the Jira DC,
 * so CTT keeps working after the DC is decommissioned.
 *
 * Expected columns (any order, extra columns ignored; header names are matched ignoring case, spaces and '_'):
 *   entityType,serverId,cloudId
 *   jira:issue,17499,10542
 * This is the format of the JCMA id-mappings API and of the ID Mapping Report. Keep a copy of the file:
 * JCMA keeps the report for only 14 days.
 *
 * Rows whose IDs are not numeric (workflows map a name to a UUID) cannot be stored and are skipped and counted.
 */
class CSVMigrationMappingLoader(
    scope: MigrationScope,
    val path: Path,
) : MigrationMappingLoader(scope) {
    private val logger = KotlinLogging.logger(this::class.java.name)
    private val completion = CompletableDeferred<LoaderStatus>()

    init {
        // A loader is created to be loaded right away. Reporting LOADING from the start means lookups made
        // while a reload is queued answer "being loaded" (503 + Retry-After) rather than "not loaded".
        setLoaderStatus(LoaderStatus(LoaderStatusCode.LOADING, "Waiting to load ID mappings from $path"))
    }

    override suspend fun load(
        dataStore: MigrationStore,
        reload: Boolean,
    ): LoaderStatus {
        try {
            // Same contract as the JCMA loader: reload=false keeps whatever the data store already holds.
            val status =
                if (reload) {
                    readMappings(dataStore)
                } else {
                    LoaderStatus(LoaderStatusCode.LOADED, "Skipping ID mappings load")
                }
            setLoaderStatus(status)
            return status
        } finally {
            // A load that did not finish (cancelled at shut-down, or an Error) must not leave waiters with LOADING.
            if (getLoaderStatus().code == LoaderStatusCode.LOADING) {
                setLoaderStatus(LoaderStatus(LoaderStatusCode.FAILED, "Loading ID mappings from $path was interrupted"))
            }
            completion.complete(getLoaderStatus())
        }
    }

    // Suspends until load() has finished: loaded, failed or interrupted. The start-up initializer uses it to wait
    // for the mappings before the web server accepts requests.
    suspend fun awaitCompletion(): LoaderStatus = completion.await()

    private fun readMappings(dataStore: MigrationStore): LoaderStatus {
        setLoaderStatus(LoaderStatus(LoaderStatusCode.LOADING, "Loading ID mappings from $path"))
        return try {
            Files.newBufferedReader(path, Charsets.UTF_8).use { parse(it, dataStore) }
        } catch (e: IOException) {
            logger.error(e) { "Failed to read ID mappings from $path" }
            LoaderStatus(LoaderStatusCode.FAILED, "Failed to read ID mappings from $path: ${e.message}")
        } catch (e: RuntimeException) {
            logger.error(e) { "Failed to store ID mappings from $path" }
            LoaderStatus(LoaderStatusCode.FAILED, "Failed to store ID mappings from $path: ${e.message}")
        }
    }

    private fun parse(
        reader: BufferedReader,
        dataStore: MigrationStore,
    ): LoaderStatus {
        val header = reader.readLine()?.removePrefix(BYTE_ORDER_MARK)
        val columns = header?.let { Columns.of(splitCSVLine(it)) }
        if (columns == null) {
            val message = "ID mapping file $path must start with a header containing entityType, serverId and cloudId"
            logger.error { "$message (got: $header)" }
            return LoaderStatus(LoaderStatusCode.FAILED, message)
        }

        val counts = Counts()
        reader.forEachLine { line ->
            if (line.isNotBlank()) {
                storeRow(splitCSVLine(line), columns, dataStore, counts)
            }
        }

        val message =
            "Loaded ${counts.stored} ID mappings for ${scope.serverBaseURL} from $path${counts.skippedSummary()}"
        if (counts.stored == 0) logger.warn { message } else logger.info { message }
        return LoaderStatus(LoaderStatusCode.LOADED, message)
    }

    private fun storeRow(
        fields: List<String>,
        columns: Columns,
        dataStore: MigrationStore,
        counts: Counts,
    ) {
        val entityType = fields.getOrNull(columns.entityType)?.trim().orEmpty()
        val serverId = fields.getOrNull(columns.serverId)?.trim()?.toLongOrNull()
        val cloudId = fields.getOrNull(columns.cloudId)?.trim()?.toLongOrNull()
        when {
            fields.size <= columns.maxIndex || entityType.isEmpty() -> counts.malformed++
            serverId == null || cloudId == null -> counts.addNonNumeric(entityType)
            else -> {
                dataStore.store(MigrationMapping(scope.serverBaseURL, entityType, serverId, cloudId))
                counts.stored++
            }
        }
    }

    private class Columns(
        val entityType: Int,
        val serverId: Int,
        val cloudId: Int,
    ) {
        val maxIndex = maxOf(entityType, serverId, cloudId)

        companion object {
            fun of(header: List<String>): Columns? {
                val names = header.map { name -> name.lowercase().filter { it.isLetter() } }
                val indices = listOf("entitytype", "serverid", "cloudid").map { names.indexOf(it) }
                return if (indices.any { it < 0 }) null else Columns(indices[0], indices[1], indices[2])
            }
        }
    }

    private class Counts {
        var stored = 0
        var malformed = 0
        private val nonNumeric = sortedMapOf<String, Int>()

        fun addNonNumeric(entityType: String) {
            nonNumeric.merge(entityType, 1, Int::plus)
        }

        fun skippedSummary(): String {
            val parts = mutableListOf<String>()
            if (nonNumeric.isNotEmpty()) {
                val byType = nonNumeric.entries.joinToString { "${it.key}: ${it.value}" }
                parts += "${nonNumeric.values.sum()} rows with non-numeric IDs ($byType)"
            }
            if (malformed > 0) parts += "$malformed malformed rows"
            return if (parts.isEmpty()) "" else "; skipped ${parts.joinToString(", ")}"
        }
    }

    private companion object {
        const val BYTE_ORDER_MARK = "﻿"
    }
}

// Splits one CSV line into fields. Handles quoted fields with commas and doubled quotes ("").
internal fun splitCSVLine(line: String): List<String> {
    val fields = mutableListOf<String>()
    val current = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            inQuotes && c == '"' && line.getOrNull(i + 1) == '"' -> {
                current.append('"')
                i++
            }
            c == '"' -> inQuotes = !inQuotes
            c == ',' && !inQuotes -> {
                fields += current.toString()
                current.clear()
            }
            else -> current.append(c)
        }
        i++
    }
    fields += current.toString()
    return fields
}
