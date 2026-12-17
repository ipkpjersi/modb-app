package io.github.manamiproject.modb.anilist

import io.github.manamiproject.modb.core.config.AnimeId
import io.github.manamiproject.modb.core.extensions.EMPTY
import io.github.manamiproject.modb.core.httpclient.HttpClient
import io.github.manamiproject.modb.core.httpclient.HttpResponse
import io.github.manamiproject.modb.core.httpclient.RequestBody
import io.github.manamiproject.modb.test.exceptionExpected
import io.github.manamiproject.modb.test.loadTestResource
import io.github.manamiproject.modb.test.shouldNotBeInvoked
import io.github.manamiproject.modb.test.tempDirectory
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import java.net.URI
import java.net.URL
import kotlin.test.Test

internal class AnilistDownloaderTest {

    private class RespondingHttpClient(private val code: Int = 200, private val body: String): HttpClient by TestHttpClient {
        var requestedUrl: URL? = null
        var requestedBody = EMPTY

        override suspend fun post(url: URL, requestBody: RequestBody, headers: Map<String, Collection<String>>): HttpResponse {
            requestedUrl = url
            requestedBody = requestBody.body
            return HttpResponse(code, body)
        }
    }

    @Nested
    inner class DownloadBatchTests {

        @Test
        fun `returns entries which can be converted`() {
            runTest {
                // given
                val httpClient = RespondingHttpClient(body = loadTestResource<String>("AnilistDownloaderTest/batch.json"))
                val downloader = AnilistDownloader(httpClient = httpClient)

                // when
                val result = downloader.downloadBatch(listOf("97590", "98085", "3"))

                // then
                assertThat(result.keys).containsExactlyInAnyOrder("97590", "98085")
                val anime = AnilistAnimeConverter.instance.convert(result["97590"]!!)
                assertThat(anime.sources).containsExactly(URI("https://anilist.co/anime/97590"))
                assertThat(anime.title).isEqualTo("Onihei")
                assertThat(anime.episodes).isEqualTo(13)
                assertThat(anime.animeSeason.year).isEqualTo(2017)
                assertThat(anime.relatedAnime).containsExactly(URI("https://anilist.co/anime/98085"))
                assertThat(anime.studios).containsExactly("studio m2")
                assertThat(anime.producers).containsExactlyInAnyOrder("techno sound", "tms entertainment", "tms music")
            }
        }

        @Test
        fun `uses the next airing episode if there is no number of episodes`() {
            runTest {
                // given
                val httpClient = RespondingHttpClient(body = loadTestResource<String>("AnilistDownloaderTest/next_airing_episode.json"))
                val downloader = AnilistDownloader(httpClient = httpClient)

                // when
                val result = downloader.downloadBatch(listOf("1"))

                // then
                assertThat(AnilistAnimeConverter.instance.convert(result["1"]!!).episodes).isEqualTo(7)
            }
        }

        @Test
        fun `requests all IDs from the API and excludes adult entries`() {
            runTest {
                // given
                val httpClient = RespondingHttpClient(body = """{"data":{"Page":{"media":[]}}}""")
                val downloader = AnilistDownloader(httpClient = httpClient)

                // when
                val result = downloader.downloadBatch(listOf("12", "34"))

                // then
                assertThat(result).isEmpty()
                assertThat(httpClient.requestedUrl).isEqualTo(URI("https://graphql.anilist.co").toURL())
                assertThat(httpClient.requestedBody).contains("\"ids\":[12,34]")
                assertThat(httpClient.requestedBody).contains("isAdult:false")
            }
        }

        @Test
        fun `throws exception on an unexpected response code`() {
            runTest {
                // given
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(code = 403, body = "denied"))

                // when
                val result = exceptionExpected<IllegalStateException> {
                    downloader.downloadBatch(listOf("1"))
                }

                // then
                assertThat(result).hasMessage("Unexpected response code [403] from [anilist.co]: [denied]")
            }
        }

        @Test
        fun `throws exception if the response body is blank`() {
            runTest {
                // given
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(body = EMPTY))

                // when
                val result = exceptionExpected<IllegalStateException> {
                    downloader.downloadBatch(listOf("1"))
                }

                // then
                assertThat(result).hasMessage("Response body was blank for [anilist.co].")
            }
        }

        @Test
        fun `throws exception if a successful response contains errors`() {
            runTest {
                // given
                val body = """{"data":{"Page":{"media":[]}},"errors":[{"message":"failure"}]}"""
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(body = body))

                // when
                val result = exceptionExpected<IllegalStateException> {
                    downloader.downloadBatch(listOf("1"))
                }

                // then
                assertThat(result).hasMessage("[anilist.co] returned errors: [$body]")
            }
        }

        @Test
        fun `throws exception if the list of entries is missing`() {
            runTest {
                // given
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(body = """{"data":null}"""))

                // when
                val result = exceptionExpected<IllegalStateException> {
                    downloader.downloadBatch(listOf("1"))
                }

                // then
                assertThat(result).hasMessage("Response of [anilist.co] doesn't contain a list of entries.")
            }
        }

        @Test
        fun `throws exception if an entry has not been requested`() {
            runTest {
                // given
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(body = """{"data":{"Page":{"media":[{"id":2}]}}}"""))

                // when
                val result = exceptionExpected<IllegalStateException> {
                    downloader.downloadBatch(listOf("1"))
                }

                // then
                assertThat(result).hasMessage("Received [anilistId=2] which has not been requested.")
            }
        }

        @Test
        fun `throws exception if there are too many IDs`() {
            runTest {
                // when
                val result = exceptionExpected<IllegalArgumentException> {
                    AnilistDownloader(httpClient = TestHttpClient).downloadBatch((1..51).map { it.toString() })
                }

                // then
                assertThat(result).hasMessage("Number of IDs must be between 1 and 50, but was [51].")
            }
        }
    }

    @Nested
    inner class DownloadTests {

        @Test
        fun `returns the raw data of a single entry`() {
            runTest {
                // given
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(body = """{"data":{"Page":{"media":[{"id":1}]}}}"""))

                // when
                val result = downloader.download("1") { shouldNotBeInvoked() }

                // then
                assertThat(result).isEqualToIgnoringWhitespace("""{"data":{"Media":{"id":1}}}""")
            }
        }

        @Test
        fun `creates dead entry if the API doesn't know the ID`() {
            runTest {
                // given
                val downloader = AnilistDownloader(httpClient = RespondingHttpClient(body = """{"data":{"Page":{"media":[]}}}"""))
                val deadEntries = mutableListOf<AnimeId>()

                // when
                val result = downloader.download("1") { deadEntries.add(it) }

                // then
                assertThat(result).isEmpty()
                assertThat(deadEntries).containsExactly("1")
            }
        }
    }

    @Nested
    inner class CompanionObjectTests {

        @Test
        fun `instance property always returns same instance`() {
            tempDirectory {
                // given
                val previous = AnilistDownloader.instance

                // when
                val result = AnilistDownloader.instance

                // then
                assertThat(result).isExactlyInstanceOf(AnilistDownloader::class.java)
                assertThat(result === previous).isTrue()
            }
        }
    }
}
