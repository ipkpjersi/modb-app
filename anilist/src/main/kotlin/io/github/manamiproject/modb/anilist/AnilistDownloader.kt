package io.github.manamiproject.modb.anilist

import io.github.manamiproject.modb.anilist.AnilistBatchDownloader.Companion.MAX_BATCH_SIZE
import io.github.manamiproject.modb.core.config.AnimeId
import io.github.manamiproject.modb.core.config.MetaDataProviderConfig
import io.github.manamiproject.modb.core.downloader.Downloader
import io.github.manamiproject.modb.core.extensions.EMPTY
import io.github.manamiproject.modb.core.extensions.neitherNullNorBlank
import io.github.manamiproject.modb.core.httpclient.APPLICATION_JSON
import io.github.manamiproject.modb.core.httpclient.HttpClient
import io.github.manamiproject.modb.core.httpclient.RequestBody
import io.github.manamiproject.modb.core.json.Json
import io.github.manamiproject.modb.core.loadResource
import io.github.manamiproject.modb.core.logging.LoggerDelegate
import kotlinx.coroutines.runBlocking

/**
 * Downloads anime data using the official API of anilist.co
 * The API returns multiple anime per response. Each of them is converted to the structure of a response for a single
 * anime, because that is what [AnilistAnimeConverter] expects.
 * @since 1.0.0
 * @property metaDataProviderConfig Configuration for downloading data.
 * @property httpClient To actually download the anime data.
 */
public class AnilistDownloader(
    private val metaDataProviderConfig: MetaDataProviderConfig = AnilistConfig,
    private val httpClient: HttpClient = AnilistHttpClient(),
) : Downloader, AnilistBatchDownloader {

    private val requestBody: String by lazy { runBlocking { loadResource("anime_download_request.graphql") } }

    override suspend fun download(id: AnimeId, onDeadEntry: suspend (AnimeId) -> Unit): String {
        val rawData = downloadBatch(listOf(id))[id]

        if (rawData == null) {
            onDeadEntry.invoke(id)
            return EMPTY
        }

        return rawData
    }

    override suspend fun downloadBatch(ids: Collection<AnimeId>): Map<AnimeId, String> {
        require(ids.size in 1..MAX_BATCH_SIZE) { "Number of IDs must be between 1 and $MAX_BATCH_SIZE, but was [${ids.size}]." }
        require(ids.all { it.toIntOrNull() != null }) { "All IDs must be numeric." }

        log.debug { "Downloading [${ids.size}] entries from [${metaDataProviderConfig.hostname()}]" }

        val response = httpClient.post(
            url = metaDataProviderConfig.buildDataDownloadLink().toURL(),
            requestBody = RequestBody(
                mediaType = APPLICATION_JSON,
                body = requestBody.replace("<<ANIME_IDS>>", ids.joinToString(",")),
            ),
        )
        val responseBody = response.bodyAsString()

        check(response.code == 200) { "Unexpected response code [${response.code}] from [${metaDataProviderConfig.hostname()}]: [${responseBody.take(MAX_ERROR_LENGTH)}]" }
        check(responseBody.neitherNullNorBlank()) { "Response body was blank for [${metaDataProviderConfig.hostname()}]." }

        val apiResponse = Json.parseJson<AnilistApiResponse>(responseBody)

        // GraphQL reports errors in the body of a successful response. Entries missing in such a response are not dead.
        check(apiResponse?.errors.isNullOrEmpty()) { "[${metaDataProviderConfig.hostname()}] returned errors: [${responseBody.take(MAX_ERROR_LENGTH)}]" }

        val media = checkNotNull(apiResponse?.data?.Page?.media) { "Response of [${metaDataProviderConfig.hostname()}] doesn't contain a list of entries." }

        return media.filterNotNull().associate { entry ->
            val withoutDecimals = restoreIntegers(entry) as Map<*, *>
            val id = withoutDecimals["id"].toString()
            check(id in ids) { "Received [anilistId=$id] which has not been requested." }
            id to Json.toJson(mapOf("data" to mapOf("Media" to withoutDecimals)))
        }
    }

    /**
     * JSON numbers are deserialized as [Double]. Without this an id such as 1535 would be written as 1535.0
     */
    private fun restoreIntegers(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.mapValues { restoreIntegers(it.value) }
        is List<*> -> value.map { restoreIntegers(it) }
        is Double -> if (value % 1.0 == 0.0) value.toLong() else value
        else -> value
    }

    public companion object {
        private val log by LoggerDelegate()
        private const val MAX_ERROR_LENGTH = 300

        /**
         * Singleton of [AnilistDownloader]
         * @since 1.0.0
         */
        public val instance: AnilistDownloader by lazy { AnilistDownloader() }
    }
}

private data class AnilistApiResponse(
    val data: AnilistApiData?,
    val errors: List<Any?>?,
)

private data class AnilistApiData(
    val Page: AnilistApiPage?,
)

private data class AnilistApiPage(
    val media: List<Map<String, Any?>?>?,
)
