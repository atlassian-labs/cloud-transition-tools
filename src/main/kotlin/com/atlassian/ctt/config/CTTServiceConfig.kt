package com.atlassian.ctt.config

import com.atlassian.ctt.data.loader.MigrationMappingLoader
import com.atlassian.ctt.data.loader.MigrationScope
import com.atlassian.ctt.data.loader.csv.CSVMigrationMappingLoader
import com.atlassian.ctt.data.loader.jcma.JCMAMigrationMappingLoader
import com.atlassian.ctt.data.store.MigrationStore
import com.atlassian.ctt.data.store.memory.MemoryMigrationStore
import com.atlassian.ctt.data.store.persistent.MigrationMappingRepository
import com.atlassian.ctt.data.store.persistent.PersistentMigrationStore
import com.atlassian.ctt.integrations.api.APIParser
import com.atlassian.ctt.integrations.api.JiraV2ApiParser
import com.atlassian.ctt.integrations.jql.JQLSanitisationLibrary
import com.atlassian.ctt.integrations.url.JiraV2URLParser
import com.atlassian.ctt.integrations.url.URLParser
import jakarta.annotation.PostConstruct
import mu.KotlinLogging
import org.springframework.beans.factory.BeanCreationException
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.io.File
import java.nio.file.Path

@Configuration
class CTTServiceConfig {
    private val logger = KotlinLogging.logger(this::class.java.name)

    @Value("\${ctt.cloudURL:#{null}}")
    internal var cloudURL: String? = null

    @Value("\${ctt.data.store:memory}")
    internal lateinit var dataStoreType: String

    @Value("\${ctt.data.loader:jcma}")
    internal lateinit var dataLoaderType: String

    // Offline mapping file, used when ctt.data.loader=csv
    @Value("\${ctt.data.csv.path:}")
    internal var csvPath: String = ""

    @Value("\${ctt.sendAnalytics}")
    internal val sendAnalytics: Boolean = true

    internal var serverAuth: MutableMap<String, String> = mutableMapOf()

    @PostConstruct
    fun checkPropertiesFile() {
        val applicationInitFile = "application.properties"
        if (!File(applicationInitFile).exists()) {
            throw BeanCreationException(
                "Error: application.properties file is missing. Sprint application won't be auto-loaded",
            )
        }

        requireNotNull(cloudURL) { "ctt.cloudURL must be set in application.properties file" }
    }

    // Accepts "your-site.atlassian.net" as well as "https://your-site.atlassian.net/"
    @Bean
    fun cloudURL(): String =
        BaseURLs.requireAbsoluteHttpURL(
            "ctt.cloudURL",
            requireNotNull(cloudURL) { "ctt.cloudURL must be set in application.properties file" },
        )

    @Bean
    fun migrationStore(repository: MigrationMappingRepository?): MigrationStore =
        when (dataStoreType) {
            "memory" -> MemoryMigrationStore()
            "persistent" -> {
                requireNotNull(repository) { "Repository must be provided for persistent data store type" }
                PersistentMigrationStore(repository)
            }

            else -> throw IllegalArgumentException("Unsupported data store type: $dataStoreType")
        }

    fun migrationMappingLoader(
        serverURL: String,
        authHeader: String,
    ): MigrationMappingLoader {
        val migrationScope = MigrationScope(cloudURL(), serverURL)
        return when (dataLoaderType) {
            "jcma" -> {
                if (authHeader.isBlank()) {
                    throw MissingDcCredentialsException(
                        "The Authorization header with Jira DC credentials is required when ctt.data.loader=jcma",
                    )
                }
                if (sendAnalytics) {
                    serverAuth[serverURL] = authHeader
                }
                JCMAMigrationMappingLoader(migrationScope, authHeader)
            }
            // Re-reads the offline file, e.g. after replacing it following an incremental migration.
            "csv" -> {
                require(csvPath.isNotBlank()) { "ctt.data.csv.path must be set when ctt.data.loader=csv" }
                CSVMigrationMappingLoader(migrationScope, Path.of(csvPath.trim()))
            }
            else -> throw IllegalArgumentException("Unsupported data loader type: $dataLoaderType")
        }
    }

    @Bean
    fun urlParser(): URLParser {
        // Only Jira V2 URL/ API is supported
        return JiraV2URLParser()
    }

    @Bean
    fun apiParser(): APIParser {
        // Only Jira V2 URL/ API is supported
        return JiraV2ApiParser()
    }

    @Bean
    fun jqlSanitisationLibrary(): JQLSanitisationLibrary = JQLSanitisationLibrary()
}
