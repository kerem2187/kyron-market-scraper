package com.kyron.scraper.scraper.chains

import com.kyron.scraper.browser.BrowserRunner
import com.kyron.scraper.config.Config
import com.kyron.scraper.macrocenter.LabelBarcodeDecoder
import com.kyron.scraper.model.RawProduct
import com.kyron.scraper.scraper.AbstractBrowserCatalogScraper
import com.kyron.scraper.util.CatalogUrls
import com.kyron.scraper.util.ProductExtraction
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.Page
import com.microsoft.playwright.Route
import com.microsoft.playwright.options.RequestOptions
import com.microsoft.playwright.options.WaitForSelectorState
import com.microsoft.playwright.options.WaitUntilState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import mu.KotlinLogging
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.util.regex.Pattern

private val log = KotlinLogging.logger {}

/**
 * Migros Sanal Market (Playwright session + direct in-session REST API with DOM fallback).
 */
class MigrosScraper(
  browser: BrowserRunner,
  knownUrls: Set<String> = emptySet(),
) : AbstractBrowserCatalogScraper(browser, knownUrls) {
  override val slug = "migros"
  override val displayName = "Migros Sanal Market"
  override val barcodeAvailable = true
  override val waitSelector = "a[href*='-p-']"

  private val base = "https://www.migros.com.tr"
  private val priorityMarkers = listOf(
    "sarkuteri", "peynir", "sut-kahvaltilik", "et-tavuk", "temel-gida",
    "makarna", "bakliyat", "yag", "sos", "konserve", "zeytin",
    "atistirmalik", "uzun-omurlu-sut", "cay", "kahve",
  )

  override fun seedUrls(): List<String> = listOf(
    "$base/sarkuteri-c-40e",
    "$base/peynir-c-40c",
    "$base/sut-kahvaltilik-c-4",
    "$base/temel-gida-c-5",
    "$base/et-tavuk-balik-c-2",
    "$base/atistirmalik-c-113fb",
    "$base/uzun-omurlu-sut-c-40a",
    "$base/icecek-c-6",
    "$base/firin-pastane-c-3",
    "$base/deterjan-temizlik-c-7",
    "$base/kisisel-bakim-kozmetik-c-8",
    "$base/bebek-c-9",
    "$base/evcil-hayvan-c-a",
  )

  private fun buildShardedSeeds(discovered: List<String>): List<String> {
    val all = (seedUrls() + discovered).distinct()
    val (priority, other) = all.partition { url ->
      priorityMarkers.any { marker -> url.contains(marker, ignoreCase = true) }
    }
        val ordered = priority.shuffled() + other.shuffled()
    val shardTotal = (System.getenv("SHARD_TOTAL")?.toIntOrNull() ?: 1).coerceAtLeast(1)
    val shardIndex = (System.getenv("SHARD_INDEX")?.toIntOrNull() ?: 0).coerceIn(0, shardTotal - 1)
    return if (shardTotal > 1) ordered.filterIndexed { i, _ -> i % shardTotal == shardIndex } else ordered
  }

  override fun catalogSeeds(): List<String> {
    val discovered = runCatching {
      browser.withPage { page ->
        page.navigate(base)
        page.waitForSelector("a[href*='-c-']", Page.WaitForSelectorOptions().setTimeout(20_000.0))
        CatalogUrls.links(Jsoup.parse(page.content(), base), "www.migros.com.tr", "-c-")
      }
    }.getOrElse {
      println("CATALOG_COVERAGE source=$slug categoryDiscoveryFailed=true fallback=true fullCatalogGuaranteed=false")
      emptyList()
    }
    println("CATALOG_COVERAGE source=$slug categories=${discovered.size} fullCatalogGuaranteed=false")
    return buildShardedSeeds(discovered)
  }

  override suspend fun scrape(emit: suspend (RawProduct) -> Unit) {
    val visited = knownUrls.map { it.substringBefore('?').trimEnd('/') }.toHashSet()
    var extracted = 0
    var restHits = 0
    var fallbackHits = 0
    val deadline = System.currentTimeMillis() + Config.maxRunMinutes * 60_000
    fun checkTime() { check(System.currentTimeMillis() < deadline) { "Source run-time budget reached" } }

    browser.withContext { context ->
      val page = context.newPage()
      page.setDefaultTimeout(20_000.0)
      val discovered = runCatching {
        page.navigate(base, Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED))
        page.waitForSelector("a[href*='-c-']", Page.WaitForSelectorOptions().setTimeout(20_000.0))
        CatalogUrls.links(Jsoup.parse(page.content(), base), "www.migros.com.tr", "-c-")
      }.getOrElse {
        println("CATALOG_COVERAGE source=$slug categoryDiscoveryFailed=true fallback=true fullCatalogGuaranteed=false")
        emptyList()
      }
      val seeds = buildShardedSeeds(discovered)
      println("CATALOG_COVERAGE source=$slug categories=${discovered.size} seeds=${seeds.size} fullCatalogGuaranteed=false")

 val prioritySet = seeds.filter { url -> priorityMarkers.any { url.contains(it, ignoreCase = true) } }.toSet()
      for (seed in seeds) {
                val maxPageNum = if (seed in prioritySet) 12 else 4
                var previousLinks: Set<String> = emptySet()
                for (pageNum in 1..maxPageNum) {
                    checkTime()
                    val pageUrl = if (pageNum == 1) seed else "$seed?sayfa=$pageNum"
                    val links = runCatching {
                        val response = page.navigate(
                            pageUrl,
                            Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED),
                        )
                        val status = response?.status() ?: 0
                        if (status !in 200..299) return@runCatching null
                        val found = runCatching {
                            page.waitForSelector(
                                waitSelector,
                                Page.WaitForSelectorOptions()
                                    .setState(WaitForSelectorState.ATTACHED)
                                    .setTimeout(8_000.0),
                            )
                        }.isSuccess
                        if (!found) return@runCatching null
                        page.evaluate("window.scrollTo(0, document.body.scrollHeight)")
                        delay(600)
                        productLinks(Jsoup.parse(page.content(), page.url()))
                    }.onFailure {
                        if (it is CancellationException) throw it
                        log.warn { "[$slug] seed failed $pageUrl: ${it.message}" }
                    }.getOrNull()
                    if (links.isNullOrEmpty() || links.toSet() == previousLinks) break
                    previousLinks = links.toSet()


        for (link in links) {
          checkTime()
          val canonical = link.substringBefore('?').trimEnd('/')
          if (!visited.add(canonical)) continue
          val viaRest = runCatching { fetchProductViaRest(context, link) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrNull()
          val product = if (viaRest != null) {
            restHits++
            viaRest
          } else {
            runCatching { scrapeProduct(link) }
              .onFailure { if (it is CancellationException) throw it; log.warn { "[$slug] product failed $link: ${it.message}" } }
              .getOrNull()?.also { fallbackHits++ }
          }
          if (product != null) {
            extracted++
            emit(product)
                    if (extracted % 25 == 0) log.info { "[$slug] progress extracted=$extracted restHits=$restHits fallbackHits=$fallbackHits"} 
          }
          delay(400)
       
        } }
      }
    }
    log.info { "[$slug] completed extracted=$extracted restHits=$restHits fallbackHits=$fallbackHits" }
    check(extracted > 0) { "[$slug] No products extracted; check HTTP access, catalog URLs and selectors" }
  }

  private fun fetchProductViaRest(context: BrowserContext, url: String): RawProduct? {
    val productId = extractProductId(url) ?: return null
        val endpoints = listOf(
            "$base/rest/products/screens/$productId",
            "$base/rest/products/$productId",
        )
        val data = endpoints.firstNotNullOfOrNull { apiUrl ->
            val response = context.request().get(
                apiUrl,
                RequestOptions.create()
                    .setTimeout(12_000.0)
                    .setHeader("Accept", "application/json, text/plain, */*")
                    .setHeader("Referer", url),
            )
            val body = try {
                if (!response.ok()) return@firstNotNullOfOrNull null
                response.text()
            } finally {
                response.dispose()
            }
            MacrocenterProductParser.detail(body, url)
        } ?: return null
    var raw = MacrocenterProductParser.product(data, url) ?: return null
    if (raw.barcode == null) {
      val images = (MacrocenterProductParser.labelImages(data) + MacrocenterProductParser.images(data))
        .distinct().take(3)
      for (image in images) {
        val code = runCatching {
          val imgResp = context.request().get(image, RequestOptions.create().setTimeout(8_000.0))
          try { if (imgResp.ok()) LabelBarcodeDecoder.decode(imgResp.body()) else null }
          finally { imgResp.dispose() }
        }.getOrNull() ?: continue
        raw = raw.copy(barcode = code)
        break
      }
    }
    return raw
  }

  override fun scrapeProduct(url: String): RawProduct? = browser.withPage { page ->
    var captured: JsonObject? = null
    val endpoint = Pattern.compile("https://www\\.migros\\.com\\.tr/rest/products/screens/[0-9]+(?:\\?.*)?")
    page.route(endpoint) { route ->
      val response = route.fetch(Route.FetchOptions().setTimeout(15_000.0))
      try {
        if (response.ok()) {
          MacrocenterProductParser.detail(response.text(), url)?.let { captured = it }
        }
        route.fulfill(Route.FulfillOptions().setResponse(response))
      } finally { response.dispose() }
    }
    page.waitForResponse(
      { endpoint.matcher(it.url()).matches() },
      Page.WaitForResponseOptions().setTimeout(20_000.0),
    ) {
      page.navigate(
        url,
        Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(20_000.0),
      )
    }
    val data = captured ?: error("Migros: no matching product API detail for $url")
    var raw = MacrocenterProductParser.product(data, url) ?: error("Migros: missing product name")
    val fallback = ProductExtraction.fromJsonLd(Jsoup.parse(page.content(), url), url)
    raw = raw.copy(
      barcode = raw.barcode ?: fallback?.barcode,
      sourceImageUrl = raw.sourceImageUrl ?: fallback?.sourceImageUrl,
    )
    if (raw.barcode == null) {
      val images = (MacrocenterProductParser.labelImages(data) + MacrocenterProductParser.images(data))
        .distinct().take(3)
      for (image in images) {
        val code = runCatching {
          val response = page.request().get(image, RequestOptions.create().setTimeout(8_000.0))
          try { if (response.ok()) LabelBarcodeDecoder.decode(response.body()) else null }
          finally { response.dispose() }
        }.getOrNull() ?: continue
        raw = raw.copy(barcode = code)
        break
      }
    }
    raw
  }

  override fun productLinks(listing: Document): List<String> =
    CatalogUrls.links(listing, "www.migros.com.tr", "-p-")

  companion object {
    private val productIdPattern = Regex("-p-([0-9a-fA-F]+)(?:[/?#]|$)")
    fun extractProductId(url: String): Long? =
      productIdPattern.find(url)?.groupValues?.getOrNull(1)?.toLongOrNull(16)
  }
}
