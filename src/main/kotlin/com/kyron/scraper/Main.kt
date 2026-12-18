package com.kyron.scraper

import com.google.cloud.firestore.FirestoreOptions
import com.kyron.scraper.browser.BrowserRunner
import com.kyron.scraper.config.Config
import com.kyron.scraper.http.PoliteFetcher
import com.kyron.scraper.scraper.ScrapeOrchestrator
import com.kyron.scraper.scraper.ScraperRegistry
import com.kyron.scraper.sheets.SheetsCatalogSync
import com.kyron.scraper.store.FirestoreRepository
import kotlinx.coroutines.runBlocking
import mu.KotlinLogging
import java.io.File
import java.util.Collections
import kotlin.system.exitProcess

private val log = KotlinLogging.logger {}

fun main(args: Array<String>) = runBlocking {
    val chains = args.firstOrNull()?.split(",")?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }
        ?: Config.enabledChains
    log.info { "== Kyron Market Scraper ==" }
    log.info { "project=${Config.projectId} database=${Config.databaseId} collection=${Config.firestoreCollection}" }
    log.info { "chains=${chains.joinToString()} maxWrites=${Config.maxWritesPerRun} maxMinutes=${Config.maxRunMinutes}" }

    val cacheFile = System.getenv("NO_BARCODE_CACHE_FILE")?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it) }
    val cachedNoBarcode = if (cacheFile != null && cacheFile.isFile) {
        cacheFile.readLines().map { it.trim() }.filter { it.startsWith("https://") }.toMutableSet()
    } else {
        mutableSetOf()
    }
    val newSkippedUrls = Collections.synchronizedSet(mutableSetOf<String>())

val knownCacheFile = System.getenv("KNOWN_URLS_CACHE_FILE")?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it) }
val knownMaxAgeHours = System.getenv("KNOWN_URLS_MAX_AGE_HOURS")?.toLongOrNull()?.coerceAtLeast(1L) ?: 24L
val nowEpochSec = System.currentTimeMillis() / 1000L
var knownCacheTs = nowEpochSec
var cachedKnownUrls: Set<String>? = null
if (knownCacheFile != null && knownCacheFile.isFile) {
val lines = knownCacheFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }
val ts = lines.firstOrNull { it.startsWith("#ts=") }?.removePrefix("#ts=")?.toLongOrNull()
val urls = lines.filter { it.startsWith("https://") }.toSet()
if (ts != null && urls.isNotEmpty() && (nowEpochSec - ts) < knownMaxAgeHours * 3600L) {
cachedKnownUrls = urls
knownCacheTs = ts
}
}
val newKnownUrls = Collections.synchronizedSet(mutableSetOf<String>())

    val firestore = FirestoreOptions.newBuilder().setProjectId(Config.projectId)
        .setDatabaseId(Config.databaseId).build().service
    firestore.use { fs ->
        val repo = FirestoreRepository(fs)
        try { repo.healthCheck() } catch (e: Exception) {
            log.error(e) { "Firestore health check FAILED" }; exitProcess(2)
        }
        val orchestrator = ScrapeOrchestrator(
    repo,
onSkippedUrl = { newSkippedUrls.add(it) },
onKnownUrl = { newKnownUrls.add(it) },
        )
        var loadedKnownUrls: Set<String> = emptySet()
        var refreshedFromFirestore = false
        try {
            BrowserRunner().use { browser ->
                val knownUrls = if (cachedKnownUrls != null) {
                    log.info { "Loaded knownUrls from local cache: count=${cachedKnownUrls!!.size} ageMin=${(nowEpochSec - knownCacheTs) / 60} (0 Firestore reads)" }
                    cachedKnownUrls!!
                } else {
                    refreshedFromFirestore = true
                    knownCacheTs = nowEpochSec
                    repo.knownSourceUrls()
                }
                loadedKnownUrls = knownUrls
                val allKnownUrls = knownUrls + cachedNoBarcode
                log.info { "knownUrls=${knownUrls.size} cachedNoBarcode=${cachedNoBarcode.size} totalKnown=${allKnownUrls.size}" }
                val managed = try { ScraperRegistry(PoliteFetcher(), browser, allKnownUrls).resolve(chains) } catch (e: Exception) {
                    log.error { e.message }; exitProcess(3)
                }
                if (managed.isEmpty()) { log.error { "No eligible sources selected" }; exitProcess(3) }
                val reports = managed.map { orchestrator.run(it) }
                reports.forEach { log.info { "SUMMARY ${it.chain}: written=${it.written} unchanged=${it.unchanged} errors=${it.errors} budget=${it.stoppedByBudget}" } }
                val written = reports.sumOf { it.written }
                val failed = reports.any { !it.successful }
                log.info { "TOTAL written=$written firestoreWrites=${repo.writesUsed} newlyCachedNoBarcode=${newSkippedUrls.size} newlyCachedKnown=${newKnownUrls.size}" }
                if (failed) exitProcess(1)
                if (Config.sheetsSyncEnabled) {
                    try {
                        val sheetReport = SheetsCatalogSync(fs).sync()
                        log.info { "SHEETS_TOTAL inserted=${sheetReport.inserted} enriched=${sheetReport.enriched} finalRows=${sheetReport.finalRows}" }
                    } catch (e: Exception) {
                        log.error(e) { "Google Sheets catalog sync FAILED" }
                        exitProcess(4)
                    }
                }
            }
        } finally {
            if (cacheFile != null && newSkippedUrls.isNotEmpty()) {
                runCatching {
                    cacheFile.parentFile?.mkdirs()
                    val merged = (cachedNoBarcode + newSkippedUrls).sorted()
                    cacheFile.writeText(merged.joinToString("\n") + "\n")
                    log.info { "Saved no-barcode URL cache: total=${merged.size} (+${newSkippedUrls.size}) path=${cacheFile.path}" }
                }.onFailure { log.warn { "Failed to save no-barcode URL cache: ${it.message}" } }
            }
            if (knownCacheFile != null && (refreshedFromFirestore || newKnownUrls.isNotEmpty())) {
                runCatching {
                    knownCacheFile.parentFile?.mkdirs()
                    val merged = (loadedKnownUrls + newKnownUrls).sorted()
                    knownCacheFile.writeText("#ts=$knownCacheTs\n" + merged.joinToString("\n") + "\n")
                    log.info { "Saved knownUrls cache: total=${merged.size} (+${newKnownUrls.size}) path=${knownCacheFile.path}" }
                }.onFailure { log.warn { "Failed to save knownUrls cache: ${it.message}" } }
            }
        }
    }
}
