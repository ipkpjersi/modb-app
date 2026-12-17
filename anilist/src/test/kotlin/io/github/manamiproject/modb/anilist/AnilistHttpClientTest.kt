package io.github.manamiproject.modb.anilist

import io.github.manamiproject.modb.core.httpclient.HttpClient
import io.github.manamiproject.modb.core.httpclient.HttpResponse
import io.github.manamiproject.modb.core.httpclient.RequestBody
import io.github.manamiproject.modb.test.tempDirectory
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.net.URL
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class AnilistHttpClientTest {

    private val url = URI("http://localhost/graphql").toURL()
    private val requestBody = RequestBody(mediaType = "application/json", body = "{}")

    private class RespondingHttpClient(private vararg val responses: HttpResponse): HttpClient by TestHttpClient {
        var invocations = 0

        override suspend fun post(url: URL, requestBody: RequestBody, headers: Map<String, Collection<String>>): HttpResponse {
            return responses[minOf(invocations++, responses.size - 1)]
        }
    }

    @Nested
    inner class PostTests {

        @ParameterizedTest
        @ValueSource(ints = [200, 400, 403, 404])
        fun `returns response without retrying`(responseCode: Int) {
            runTest {
                // given
                val delegate = RespondingHttpClient(HttpResponse(responseCode, "body"))
                val waited = mutableListOf<Duration>()
                val client = AnilistHttpClient(delegate) { waited.add(it) }

                // when
                val result = client.post(url, requestBody)

                // then
                assertThat(result.code).isEqualTo(responseCode)
                assertThat(result.bodyAsString()).isEqualTo("body")
                assertThat(delegate.invocations).isOne()
                assertThat(waited).isEmpty()
            }
        }

        @Test
        fun `waits for as long as the API asks for`() {
            runTest {
                // given
                val delegate = RespondingHttpClient(
                    HttpResponse(429, "limit", mutableMapOf("Retry-After" to listOf("200"))),
                    HttpResponse(200, "success"),
                )
                val waited = mutableListOf<Duration>()
                val client = AnilistHttpClient(delegate) { waited.add(it) }

                // when
                val result = client.post(url, requestBody)

                // then
                assertThat(result.bodyAsString()).isEqualTo("success")
                assertThat(waited).containsExactly(201.seconds)
            }
        }

        @ParameterizedTest
        @ValueSource(ints = [429, 500, 503])
        fun `waits at least a minute and longer with each attempt`(responseCode: Int) {
            runTest {
                // given
                val delegate = RespondingHttpClient(
                    HttpResponse(responseCode, "error"),
                    HttpResponse(responseCode, "error"),
                    HttpResponse(200, "success"),
                )
                val waited = mutableListOf<Duration>()
                val client = AnilistHttpClient(delegate) { waited.add(it) }

                // when
                val result = client.post(url, requestBody)

                // then
                assertThat(result.bodyAsString()).isEqualTo("success")
                assertThat(waited).containsExactly(60.seconds, 120.seconds)
            }
        }

        @Test
        fun `gives up after five retries and returns the last response`() {
            runTest {
                // given
                val delegate = RespondingHttpClient(HttpResponse(429, "limit"))
                val client = AnilistHttpClient(delegate) { }

                // when
                val result = client.post(url, requestBody)

                // then
                assertThat(result.code).isEqualTo(429)
                assertThat(delegate.invocations).isEqualTo(6)
            }
        }
    }

    @Nested
    inner class CompanionObjectTests {

        @Test
        fun `instance property always returns same instance`() {
            tempDirectory {
                // given
                val previous = AnilistHttpClient.instance

                // when
                val result = AnilistHttpClient.instance

                // then
                assertThat(result).isExactlyInstanceOf(AnilistHttpClient::class.java)
                assertThat(result === previous).isTrue()
            }
        }
    }
}
