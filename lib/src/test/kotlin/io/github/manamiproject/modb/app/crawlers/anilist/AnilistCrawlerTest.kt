package io.github.manamiproject.modb.app.crawlers.anilist

import io.github.manamiproject.modb.anilist.AnilistBatchDownloader
import io.github.manamiproject.modb.anilist.AnilistConfig
import io.github.manamiproject.modb.app.TestAppConfig
import io.github.manamiproject.modb.app.TestDeadEntriesAccessor
import io.github.manamiproject.modb.app.TestDownloadControlStateAccessor
import io.github.manamiproject.modb.app.config.Config
import io.github.manamiproject.modb.app.crawlers.IdRangeSelector
import io.github.manamiproject.modb.app.dataset.DeadEntriesAccessor
import io.github.manamiproject.modb.app.downloadcontrolstate.DownloadControlStateAccessor
import io.github.manamiproject.modb.core.config.AnimeId
import io.github.manamiproject.modb.core.config.MetaDataProviderConfig
import io.github.manamiproject.modb.core.extensions.Directory
import io.github.manamiproject.modb.core.extensions.readFile
import io.github.manamiproject.modb.test.exceptionExpected
import io.github.manamiproject.modb.test.tempDirectory
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatNoException
import org.junit.jupiter.api.Nested
import kotlin.io.path.listDirectoryEntries
import kotlin.test.Test

internal class AnilistCrawlerTest {

    @Nested
    inner class StartTests {

        @Test
        fun `doesn't do anything if the list of IDs is empty`() {
            // given
            val testIdRangeSelector = object : IdRangeSelector<Int> {
                override suspend fun idDownloadList(): List<Int> = emptyList()
            }

            val crawler = AnilistCrawler(
                appConfig = TestAppConfig,
                downloader = FakeBatchDownloader(),
                deadEntriesAccess = TestDeadEntriesAccessor,
                idRangeSelector = testIdRangeSelector
            )

            // when
            assertThatNoException().isThrownBy {
                runTest { crawler.start() }
            }
        }

        @Test
        fun `downloads entries in batches and saves each of them`() {
            tempDirectory {
                // given
                val ids = (1..120).toList()
                val downloader = FakeBatchDownloader()
                val crawler = createCrawler(tempDir, ids, downloader)

                // when
                crawler.start()

                // then
                assertThat(downloader.requests.map { it.size }).containsExactly(50, 50, 20)
                ids.forEach { id ->
                    assertThat(tempDir.resolve("$id.json").readFile()).isEqualTo("content of $id")
                }
            }
        }

        @Test
        fun `adds missing IDs which have never been seen to the dead entries without requesting them again`() {
            tempDirectory {
                // given
                val downloader = FakeBatchDownloader(unavailable = setOf("2"))
                val deadEntries = mutableListOf<AnimeId>()
                val crawler = createCrawler(tempDir, listOf(1, 2, 3), downloader, deadEntries = deadEntries)

                // when
                crawler.start()

                // then
                assertThat(downloader.requests).hasSize(1)
                assertThat(deadEntries).containsExactly("2")
                assertThat(tempDir.listDirectoryEntries()).hasSize(2)
            }
        }

        @Test
        fun `known anime is not a dead entry if it is available when requested again`() {
            tempDirectory {
                // given
                val downloader = FakeBatchDownloader(unavailableOnFirstRequest = setOf("2"))
                val deadEntries = mutableListOf<AnimeId>()
                val crawler = createCrawler(tempDir, listOf(1, 2, 3), downloader, known = setOf("2"), deadEntries = deadEntries)

                // when
                crawler.start()

                // then
                assertThat(downloader.requests).containsExactly(listOf("1", "2", "3"), listOf("2"))
                assertThat(deadEntries).isEmpty()
                assertThat(tempDir.resolve("2.json").readFile()).isEqualTo("content of 2")
            }
        }

        @Test
        fun `known anime is a dead entry if it is still missing when requested again`() {
            tempDirectory {
                // given
                val downloader = FakeBatchDownloader(unavailable = setOf("2"))
                val deadEntries = mutableListOf<AnimeId>()
                val crawler = createCrawler(tempDir, listOf(1, 2, 3), downloader, known = setOf("2"), deadEntries = deadEntries)

                // when
                crawler.start()

                // then
                assertThat(downloader.requests).hasSize(2)
                assertThat(deadEntries).containsExactly("2")
            }
        }

        @Test
        fun `requests IDs again if nothing was returned`() {
            tempDirectory {
                // given
                val downloader = FakeBatchDownloader(unavailableOnFirstRequest = setOf("1", "2"))
                val deadEntries = mutableListOf<AnimeId>()
                val crawler = createCrawler(tempDir, listOf(1, 2), downloader, deadEntries = deadEntries)

                // when
                crawler.start()

                // then
                assertThat(downloader.requests).hasSize(2)
                assertThat(deadEntries).isEmpty()
            }
        }

        @Test
        fun `throws exception instead of adding dead entries if too many known anime are missing`() {
            tempDirectory {
                // given
                val ids = (1..11).toList()
                val known = ids.map { it.toString() }.toSet()
                val deadEntries = mutableListOf<AnimeId>()
                val crawler = createCrawler(tempDir, ids, FakeBatchDownloader(unavailable = known), known = known, deadEntries = deadEntries)

                // when
                val result = exceptionExpected<IllegalStateException> {
                    crawler.start()
                }

                // then
                assertThat(result).hasMessageStartingWith("[11] known entries of [anilist.co] are missing in a single batch.")
                assertThat(deadEntries).isEmpty()
            }
        }
    }

    @Nested
    inner class CompanionObjectTests {

        @Test
        fun `instance property always returns same instance`() {
            tempDirectory {
                // given
                val previous = AnilistCrawler.instance

                // when
                val result = AnilistCrawler.instance

                // then
                assertThat(result).isExactlyInstanceOf(AnilistCrawler::class.java)
                assertThat(result === previous).isTrue()
            }
        }
    }

    private class FakeBatchDownloader(
        private val unavailable: Set<AnimeId> = emptySet(),
        private val unavailableOnFirstRequest: Set<AnimeId> = emptySet(),
    ): AnilistBatchDownloader {
        val requests = mutableListOf<List<AnimeId>>()

        override suspend fun downloadBatch(ids: Collection<AnimeId>): Map<AnimeId, String> {
            val missing = if (requests.isEmpty()) unavailable + unavailableOnFirstRequest else unavailable
            requests.add(ids.toList())
            return (ids - missing).associateWith { "content of $it" }
        }
    }

    private fun createCrawler(
        directory: Directory,
        ids: List<Int>,
        downloader: AnilistBatchDownloader,
        known: Set<AnimeId> = emptySet(),
        deadEntries: MutableList<AnimeId> = mutableListOf(),
    ) = AnilistCrawler(
        appConfig = object : Config by TestAppConfig {
            override fun workingDir(metaDataProviderConfig: MetaDataProviderConfig): Directory = directory
        },
        metaDataProviderConfig = object: MetaDataProviderConfig by AnilistConfig {
            override fun isTestContext(): Boolean = true
        },
        downloader = downloader,
        deadEntriesAccess = object: DeadEntriesAccessor by TestDeadEntriesAccessor {
            override suspend fun addDeadEntry(animeId: AnimeId, metaDataProviderConfig: MetaDataProviderConfig) {
                deadEntries.add(animeId)
            }
        },
        idRangeSelector = object: IdRangeSelector<Int> {
            override suspend fun idDownloadList(): List<Int> = ids
        },
        downloadControlStateAccessor = object: DownloadControlStateAccessor by TestDownloadControlStateAccessor {
            override suspend fun dcsEntryExists(metaDataProviderConfig: MetaDataProviderConfig, animeId: AnimeId): Boolean = animeId in known
        },
    )
}
