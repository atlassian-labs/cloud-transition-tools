package com.atlassian.ctt.data.loader.csv

import com.atlassian.ctt.config.BaseURLs
import com.atlassian.ctt.data.loader.LoaderStatusCode
import com.atlassian.ctt.data.loader.MigrationScope
import com.atlassian.ctt.service.CTTService
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import mu.KotlinLogging
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/*
 * Loads the offline ID mapping file at start-up when ctt.data.loader=csv, so no /rest/v1/load call is needed.
 *
 *   ctt.data.loader = csv
 *   ctt.data.csv.path = /etc/ctt/id-mappings.csv
 *   ctt.data.csv.serverBaseURL = https://jira.example.com
 *
 * Runs after all beans are created and before the web server accepts requests, so CTT starts serving only
 * once the mappings are loaded. A missing or unreadable file, or a file without the expected header, stops
 * start-up. If loading takes longer than ctt.data.csv.loadTimeoutSeconds, start-up continues and lookups
 * answer 503 until loading finishes.
 */
@Component
@ConditionalOnProperty(prefix = "ctt.data", name = ["loader"], havingValue = "csv")
class CSVMappingInitializer(
    private val ctt: CTTService,
    @param:Value("\${ctt.data.csv.path:}") private val path: String,
    @param:Value("\${ctt.data.csv.serverBaseURL:}") private val serverBaseURL: String,
    @param:Value("\${ctt.data.csv.loadTimeoutSeconds:$DEFAULT_LOAD_TIMEOUT_SECONDS}") private val timeoutSeconds: Long,
) : SmartInitializingSingleton {
    private val logger = KotlinLogging.logger(this::class.java.name)

    override fun afterSingletonsInstantiated() {
        val scope = MigrationScope(ctt.cloudURL, BaseURLs.requireOrigin("ctt.data.csv.serverBaseURL", serverBaseURL))
        val loader = CSVMigrationMappingLoader(scope, mappingFile())
        logger.info { "Loading ID mappings for ${scope.serverBaseURL} from ${loader.path}" }

        ctt.load(loader, reload = true)
        val status = runBlocking { withTimeoutOrNull(timeoutSeconds.seconds) { loader.awaitCompletion() } }

        when (status?.code) {
            LoaderStatusCode.LOADED -> logger.info { "ID mappings ready: ${status.message}" }
            null -> logger.warn { "ID mappings still loading after $timeoutSeconds s; lookups return 503 until done" }
            else -> error("Could not load ID mappings from ${loader.path}: ${status.message}")
        }
    }

    private fun mappingFile(): Path {
        require(path.isNotBlank()) { "ctt.data.csv.path must be set when ctt.data.loader=csv" }
        val file = Path.of(path.trim()).toAbsolutePath().normalize()
        require(Files.isRegularFile(file) && Files.isReadable(file)) {
            "ctt.data.csv.path does not point to a readable file: $file"
        }
        return file
    }

    companion object {
        const val DEFAULT_LOAD_TIMEOUT_SECONDS = 1800L
    }
}
