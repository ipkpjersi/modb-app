package io.github.manamiproject.modb.app.crawlers.anilist

import io.github.manamiproject.modb.anilist.AnilistBatchDownloader
import io.github.manamiproject.modb.anilist.AnilistBatchDownloader.Companion.MAX_BATCH_SIZE
import io.github.manamiproject.modb.anilist.AnilistConfig
import io.github.manamiproject.modb.anilist.AnilistDownloader
import io.github.manamiproject.modb.anilist.AnilistHttpClient
import io.github.manamiproject.modb.app.config.AppConfig
import io.github.manamiproject.modb.app.config.Config
import io.github.manamiproject.modb.app.crawlers.CappedIdRangeSelector
import io.github.manamiproject.modb.app.crawlers.Crawler
import io.github.manamiproject.modb.app.crawlers.IdRangeSelector
import io.github.manamiproject.modb.app.crawlers.IntegerBasedIdRangeSelector
import io.github.manamiproject.modb.app.dataset.DeadEntriesAccessor
import io.github.manamiproject.modb.app.dataset.DefaultDeadEntriesAccessor
import io.github.manamiproject.modb.app.downloadcontrolstate.DefaultDownloadControlStateAccessor
import io.github.manamiproject.modb.app.downloadcontrolstate.DownloadControlStateAccessor
import io.github.manamiproject.modb.app.network.SuspendableHttpClient
import io.github.manamiproject.modb.core.config.AnimeId
import io.github.manamiproject.modb.core.config.MetaDataProviderConfig
import io.github.manamiproject.modb.core.coverage.KoverIgnore
import io.github.manamiproject.modb.core.excludeFromTestContext
import io.github.manamiproject.modb.core.extensions.writeToFile
import io.github.manamiproject.modb.core.logging.LoggerDelegate
import io.github.manamiproject.modb.core.random
import kotlinx.coroutines.delay
import kotlin.time.DurationUnit.MILLISECONDS
import kotlin.time.toDuration

/**
 * Implementation of [Crawler] for `anilist.co`.
 * Uses [IntegerBasedIdRangeSelector] to determine which data to download.
 * Uses the official API which returns up to [MAX_BATCH_SIZE] anime per request.
 * Includes a hard coded random waiting time which keeps the crawler below the rate limit of 30 requests per minute.
 * @since 1.0.0
 * @property appConfig Application specific configuration. Uses [AppConfig] by default.
 * @property metaDataProviderConfig Configuration for a specific metadata provider.
 * @property deadEntriesAccess Access to dead entries files.
 * @property idRangeSelector Delivers the IDs to download.
 * @property downloader Downloads multiple anime at once.
 * @property downloadControlStateAccessor Access to DCS files. Used to tell known anime from IDs which have never been seen.
 */
class AnilistCrawler(
    private val appConfig: Config = AppConfig.instance,
    private val metaDataProviderConfig: MetaDataProviderConfig = AnilistConfig,
    private val deadEntriesAccess: DeadEntriesAccessor = DefaultDeadEntriesAccessor.instance,
    private val idRangeSelector: IdRangeSelector<Int> = CappedIdRangeSelector(
        metaDataProviderConfig = metaDataProviderConfig,
        delegate = IntegerBasedIdRangeSelector(
            metaDataProviderConfig = metaDataProviderConfig,
            highestIdDetector = AnilistHighestIdDetector.instance,
        ),
    ),
    private val downloader: AnilistBatchDownloader = AnilistDownloader(
        httpClient = SuspendableHttpClient(
            httpClient = AnilistHttpClient.instance,
        ),
    ),
    private val downloadControlStateAccessor: DownloadControlStateAccessor = DefaultDownloadControlStateAccessor.instance,
): Crawler {

    override suspend fun start() {
        log.info { "Starting crawler for [${metaDataProviderConfig.hostname()}]." }

        val idDownloadList = idRangeSelector.idDownloadList()

        when {
            idDownloadList.isEmpty() -> log.info { "No IDs left for [${metaDataProviderConfig.hostname()}] crawler to download." }
            else -> startDownload(idDownloadList)
        }

        log.info { "Finished crawling data for [${metaDataProviderConfig.hostname()}]." }
    }

    private suspend fun startDownload(idDownloadList: List<Int>) {
        val batches = idDownloadList.map { it.toString() }.chunked(MAX_BATCH_SIZE)

        batches.forEachIndexed { index, ids ->
            log.debug { "Downloading batch ${index+1}/${batches.size} for [${metaDataProviderConfig.hostname()}]" }

            val downloaded = downloadAndSave(ids)
            val missing = ids - downloaded

            if (missing.isNotEmpty()) {
                handleMissingEntries(missing, isWholeBatchMissing = downloaded.isEmpty())
            }
        }
    }

    private suspend fun downloadAndSave(ids: List<AnimeId>): Set<AnimeId> {
        wait()

        val entries = downloader.downloadBatch(ids)

        entries.forEach { (animeId, rawData) ->
            rawData.writeToFile(appConfig.workingDir(metaDataProviderConfig).resolve("$animeId.${metaDataProviderConfig.fileSuffix()}"), true)
        }

        return entries.keys
    }

    /**
     * Adding a dead entry deletes the data which has been collected for it. An incomplete response must not have that
     * effect. Therefore missing entries are requested again if known anime are affected or if nothing was returned.
     */
    private suspend fun handleMissingEntries(missing: List<AnimeId>, isWholeBatchMissing: Boolean) {
        val isRecheckRequired = isWholeBatchMissing || knownEntries(missing).isNotEmpty()

        val deadEntries = when {
            isRecheckRequired -> missing - downloadAndSave(missing)
            else -> missing
        }

        val knownDeadEntries = knownEntries(deadEntries)
        check(knownDeadEntries.size <= MAX_KNOWN_DEAD_ENTRIES_PER_BATCH) {
            "[${knownDeadEntries.size}] known entries of [${metaDataProviderConfig.hostname()}] are missing in a single batch. This is more likely a problem of the API than deleted entries: [${knownDeadEntries.joinToString(", ")}]"
        }

        deadEntries.forEach { deadEntriesAccess.addDeadEntry(it, metaDataProviderConfig) }
    }

    private suspend fun knownEntries(ids: List<AnimeId>): List<AnimeId> = ids.filter { downloadControlStateAccessor.dcsEntryExists(metaDataProviderConfig, it) }

    @KoverIgnore
    private suspend fun wait() {
        excludeFromTestContext(metaDataProviderConfig) {
            delay(random(3500, 4500).toDuration(MILLISECONDS))
        }
    }

    companion object {
        private val log by LoggerDelegate()
        private const val MAX_KNOWN_DEAD_ENTRIES_PER_BATCH = 10

        /**
         * Singleton of [AnilistCrawler]
         * @since 1.0.0
         */
        val instance: AnilistCrawler by lazy { AnilistCrawler() }
    }
}