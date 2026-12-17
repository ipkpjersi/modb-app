package io.github.manamiproject.modb.anilist

import io.github.manamiproject.modb.core.coverage.KoverIgnore
import io.github.manamiproject.modb.core.httpclient.Browser
import io.github.manamiproject.modb.core.httpclient.BrowserType
import io.github.manamiproject.modb.core.httpclient.DefaultHttpClient
import io.github.manamiproject.modb.core.httpclient.HeaderCreator
import io.github.manamiproject.modb.core.httpclient.HttpClient
import io.github.manamiproject.modb.core.httpclient.HttpResponse
import io.github.manamiproject.modb.core.httpclient.RequestBody
import io.github.manamiproject.modb.core.logging.LoggerDelegate
import kotlinx.coroutines.delay
import java.net.URL
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [HttpClient] for the official API of anilist which respects its rate limit.
 * A rate limited request (429) or a server error is retried, but never earlier than the API asks for.
 * Every other response is returned as is. A 403 in particular is not retried, because repeating a rejected request
 * doesn't change the outcome.
 * @since 5.1.1
 * @property delegate HttpClient which is used under the hood. Must not retry rate limited requests on its own, because it doesn't know how long the API wants us to wait.
 * @property waitFor Suspends for the given time.
 */
public class AnilistHttpClient(
    private val delegate: HttpClient = DefaultHttpClient(
        headerCreator = AnilistApiHeaderCreator,
        retryServerErrors = false,
    ),
    private val waitFor: suspend (Duration) -> Unit = { delay(it) },
): HttpClient by delegate {

    override suspend fun post(url: URL, requestBody: RequestBody, headers: Map<String, Collection<String>>): HttpResponse {
        var response = delegate.post(url, requestBody, headers)
        var attempt = 1

        while (isRetryable(response) && attempt <= MAX_RETRIES) {
            val waitingTime = waitingTime(response, attempt)
            log.warn { "Anilist responds with ${response.code}. Retrying in $waitingTime (attempt $attempt of $MAX_RETRIES)." }
            response.close()
            waitFor(waitingTime)
            response = delegate.post(url, requestBody, headers)
            attempt++
        }

        return response
    }

    private fun isRetryable(response: HttpResponse): Boolean = response.code == 429 || response.code in 500..599

    private fun waitingTime(response: HttpResponse, attempt: Int): Duration {
        val requestedByApi = response.headers["retry-after"]?.firstOrNull()?.trim()?.toLongOrNull() ?: 0L
        return maxOf(requestedByApi + 1, MIN_WAIT_IN_SECONDS * attempt).seconds
    }

    public companion object {
        private val log by LoggerDelegate()
        private const val MAX_RETRIES = 5

        /** Exceeding the rate limit results in a timeout of one minute. */
        private const val MIN_WAIT_IN_SECONDS = 60L

        /**
         * Singleton of [AnilistHttpClient]
         * @since 1.0.0
         */
        public val instance: AnilistHttpClient by lazy { AnilistHttpClient() }
    }
}

/**
 * The API is meant to be used by programs. Therefore the client identifies itself as such instead of using the
 * headers of a browser.
 */
@KoverIgnore
private object AnilistApiHeaderCreator: HeaderCreator {
    override fun createHeadersFor(url: URL, browserType: BrowserType): Map<String, Collection<String>> = mapOf(
        "accept" to listOf("application/json"),
        "user-agent" to listOf("anime-metadata-client"),
    )

    override fun createHeadersFor(url: URL, browser: Browser, browserType: BrowserType): Map<String, Collection<String>> = createHeadersFor(url, browserType)
}
