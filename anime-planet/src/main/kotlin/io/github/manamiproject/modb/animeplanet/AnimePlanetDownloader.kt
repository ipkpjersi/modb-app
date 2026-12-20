package io.github.manamiproject.modb.animeplanet

import io.github.manamiproject.modb.core.config.AnimeId
import io.github.manamiproject.modb.core.config.MetaDataProviderConfig
import io.github.manamiproject.modb.core.coroutines.ModbDispatchers.LIMITED_NETWORK
import io.github.manamiproject.modb.core.coverage.KoverIgnore
import io.github.manamiproject.modb.core.downloader.Downloader
import io.github.manamiproject.modb.core.excludeFromTestContext
import io.github.manamiproject.modb.core.extensions.EMPTY
import io.github.manamiproject.modb.core.extensions.neitherNullNorBlank
import io.github.manamiproject.modb.core.httpclient.DefaultHttpClient
import io.github.manamiproject.modb.core.httpclient.HttpClient
import io.github.manamiproject.modb.core.httpclient.HttpResponse
import io.github.manamiproject.modb.core.logging.LoggerDelegate
import io.github.manamiproject.modb.core.random
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Downloads anime data from anime-planet.com
 * @since 1.0.0
 * @property metaDataProviderConfig Configuration for downloading data.
 * @property httpClient To actually download the anime data.
 */
public class AnimePlanetDownloader(
    private val metaDataProviderConfig: MetaDataProviderConfig = AnimePlanetConfig,
    private val httpClient: HttpClient = DefaultHttpClient(isTestContext = metaDataProviderConfig.isTestContext()),
) : Downloader {

    override suspend fun download(id: AnimeId, onDeadEntry: suspend (AnimeId) -> Unit): String = withContext(LIMITED_NETWORK) {
        log.debug { "Downloading [animePlanetId=$id]" }

        var response = request(id)
        var responseBody = response.bodyAsString()
        var attempt = 1

        // A temporary error on their side is delivered as a regular page. Saving it would leave a file which cannot be
        // converted.
        while (isErrorPage(responseBody) && attempt <= MAX_RETRIES) {
            log.warn { "Received an error page for [animePlanetId=$id]. Retrying (attempt $attempt of $MAX_RETRIES)." }
            waitBeforeRetry()
            response = request(id)
            responseBody = response.bodyAsString()
            attempt++
        }

        check(!isErrorPage(responseBody)) { "Still received an error page for [animePlanetId=$id] after [$MAX_RETRIES] retries." }

        check(responseBody.neitherNullNorBlank()) { "Response body was blank for [animePlanetId=$id] with response code [${response.code}]" }

        if (responseBody.contains("You searched for") && responseBody.contains("...but we couldn't find anything.")) {
            onDeadEntry.invoke(id)
            return@withContext EMPTY
        }

        return@withContext when(response.code) {
            200 -> responseBody
            else -> throw IllegalStateException("Unable to determine the correct case for [animePlanetId=$id], [responseCode=${response.code}]")
        }
    }

    private suspend fun request(id: AnimeId): HttpResponse = httpClient.get(
        url = metaDataProviderConfig.buildDataDownloadLink(id).toURL(),
        headers = mapOf("host" to listOf("www.${metaDataProviderConfig.hostname()}")),
    )

    private fun isErrorPage(responseBody: String): Boolean = responseBody.contains("<title>Whoops! | Anime-Planet")

    @KoverIgnore
    private suspend fun waitBeforeRetry() {
        excludeFromTestContext(metaDataProviderConfig) {
            delay(random(30000, 60000))
        }
    }

    public companion object {
        private val log by LoggerDelegate()
        private const val MAX_RETRIES = 3

        /**
         * Singleton of [AnimePlanetDownloader]
         * @since 1.0.0
         */
        public val instance: AnimePlanetDownloader by lazy { AnimePlanetDownloader() }
    }
}